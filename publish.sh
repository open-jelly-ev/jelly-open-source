#!/bin/bash
# Publica apps do repo na "app store" da IHU (bucket público GCS).
# Uso: ./publish.sh dashcam | netprobe | settings | store | <arquivo.apk|.apkm> | all | reindex
# Fluxo: <dir>/build.sh -> aapt2 badging -> sha256 -> gsutil cp -> merge index.json
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"

# Config da sua loja (gitignored) — copiar store.env.example e ajustar.
#   APPSTORE_GCLOUD_PROJECT  projeto GCP dono do bucket
#   APPSTORE_BUCKET          bucket GCS público (APKs + index.json)
[ -f "$ROOT/store.env" ] && . "$ROOT/store.env"
: "${APPSTORE_GCLOUD_PROJECT:?defina APPSTORE_GCLOUD_PROJECT em store.env}"
: "${APPSTORE_BUCKET:?defina APPSTORE_BUCKET em store.env}"
PROJECT="$APPSTORE_GCLOUD_PROJECT"
BUCKET="$APPSTORE_BUCKET"
BASE_URL="https://storage.googleapis.com/$BUCKET"

SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BT="$(ls -d "$SDK"/build-tools/*/ | sort -V | tail -1)"

# gsutil precisa do projeto pra falar com a API
if [ "$(gcloud config get-value project 2>/dev/null)" != "$PROJECT" ]; then
    gcloud config set project "$PROJECT" >/dev/null
fi

publish_one() {
    local dir="$1"
    local out="$ROOT/$dir/build"

    echo "=== build: $dir"
    "$ROOT/$dir/build.sh"

    # APK final assinado = o .apk de build/ que nao e' artefato intermediario
    local apk
    apk="$(find "$out" -maxdepth 1 -name '*.apk' ! -name 'app-*' | head -1)"
    [ -n "$apk" ] || { echo "ERRO: nenhum APK final em $out"; return 1; }

    publish_apk "$apk"
}

# Publica um .apk ou .apkm (bundle: zip com base.apk + splits) ja' pronto —
# usado p/ apps de terceiros (Waze, microG, Spotify...) que nao tem build.sh.
# Badging vem do base.apk (bundle: extraido do zip). LABEL=<nome> por env
# sobrescreve o application-label (ex.: duas versoes do Spotify).
publish_apk() {
    local file="$1" ext base
    ext="${file##*.}"
    base="$(basename "$file" ".$ext")"

    local badging_src="$file" tmpdir=""
    if [ "$ext" = "apkm" ]; then
        tmpdir="$(mktemp -d -t appstore-apkm)"
        unzip -o -q "$file" base.apk -d "$tmpdir" \
            || { echo "ERRO: $file sem base.apk"; rm -rf "$tmpdir"; return 1; }
        badging_src="$tmpdir/base.apk"
    fi

    local badging pkg vcode vname label
    badging="$("$BT/aapt2" dump badging "$badging_src")"
    [ -n "$tmpdir" ] && rm -rf "$tmpdir"
    pkg="$(echo "$badging" | sed -n "s/^package: name='\([^']*\)'.*/\1/p" | head -1)"
    vcode="$(echo "$badging" | sed -n "s/^package: name='[^']*' versionCode='\([^']*\)'.*/\1/p" | head -1)"
    vname="$(echo "$badging" | sed -n "s/^package: name='[^']*' versionCode='[^']*' versionName='\([^']*\)'.*/\1/p" | head -1)"
    label="$(echo "$badging" | sed -n "s/^application-label:'\([^']*\)'.*/\1/p" | head -1)"
    [ -n "$pkg" ] && [ -n "$vcode" ] && [ -n "$vname" ] || { echo "ERRO: badging ilegível em $file"; return 1; }
    [ -n "$label" ] || label="$pkg"
    label="${LABEL:-$label}"

    local size sha remote
    size="$(stat -f%z "$file")"
    sha="$(shasum -a 256 "$file" | awk '{print $1}')"
    case "$base" in *-"$vname") remote="$pkg/$base.$ext" ;; *) remote="$pkg/$base-$vname.$ext" ;; esac

    echo "  $pkg $vname (vc$vcode, $size bytes)"
    gsutil -h "Cache-Control:no-cache" cp "$file" "gs://$BUCKET/$remote"

    merge_index "$pkg" "$label" "$vname" "$vcode" "$remote" "$size" "$sha"
    echo "  -> $BASE_URL/$remote"
}

fetch_index() {  # $1 = destino local
    local err; err="$(mktemp -t appstore-err)"
    # Só trata "objeto não existe" como índice novo — qualquer outra falha
    # (auth, rede, 403) aborta para não sobrescrever o índice remoto.
    if ! gsutil cp "gs://$BUCKET/index.json" "$1" 2>"$err"; then
        if grep -qiE 'no urls matched|notfound|404' "$err"; then
            echo '{"schema":1,"apps":[]}' > "$1"
        else
            cat "$err" >&2
            rm -f "$err"
            echo "ERRO: falha ao baixar index.json (não é 404) — abortando" >&2
            return 1
        fi
    fi
    rm -f "$err"
}

upload_index() {  # $1 = fonte local
    gsutil -h "Cache-Control:no-cache" -h "Content-Type:application/json" \
        cp "$1" "gs://$BUCKET/index.json"
}

merge_index() {
    local pkg="$1" label="$2" vname="$3" vcode="$4" remote="$5" size="$6" sha="$7"
    local tmp; tmp="$(mktemp -t appstore-index)"
    fetch_index "$tmp" || { rm -f "$tmp"; return 1; }

    PKG="$pkg" LABEL="$label" VNAME="$vname" VCODE="$vcode" \
    REMOTE="$remote" SIZE="$size" SHA="$sha" BASE_URL="$BASE_URL" \
    python3 - "$tmp" <<'PY'
import json, os, sys, datetime

path = sys.argv[1]
try:
    idx = json.load(open(path))
except Exception:
    idx = {"schema": 1, "apps": []}

now = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
idx["schema"] = 1
idx["generatedAt"] = now
idx["baseUrl"] = os.environ["BASE_URL"]

ver = {
    "versionName": os.environ["VNAME"],
    "versionCode": int(os.environ["VCODE"]),
    "apk": os.environ["REMOTE"],
    "sizeBytes": int(os.environ["SIZE"]),
    "sha256": os.environ["SHA"],
    "publishedAt": now,
}

apps = idx.setdefault("apps", [])
cur = next((a for a in apps if a.get("package") == os.environ["PKG"]), None)
if cur is None:
    cur = {"package": os.environ["PKG"], "name": os.environ["LABEL"], "versions": []}
    apps.append(cur)
cur["name"] = os.environ["LABEL"]

versions = cur.get("versions") or []
if not versions and cur.get("latest"):
    versions.append(cur["latest"])  # migração: latest vira histórico

versions = [v for v in versions if v.get("versionCode") != ver["versionCode"]]
versions.append(ver)
versions.sort(key=lambda v: -v["versionCode"])
cur["versions"] = versions
cur["latest"] = versions[0]

apps.sort(key=lambda a: a["package"])
json.dump(idx, open(path, "w"), indent=2, ensure_ascii=False)
PY

    upload_index "$tmp"
    rm -f "$tmp"
}

reindex() {
    local tmp lines; tmp="$(mktemp -t appstore-index)"; lines="$(mktemp -t appstore-reindex)"
    fetch_index "$tmp" || { rm -f "$tmp" "$lines"; return 1; }
    : > "$lines"

    # Reconstrói versions[] a partir do que existe de verdade no bucket —
    # badging do binário é autoritativo p/ pkg/versionCode/versionName.
    gsutil ls -l "gs://$BUCKET/*/*.apk" | while read -r size date obj _rest; do
        case "$obj" in gs://*) ;; *) continue ;; esac
        rel="${obj#gs://$BUCKET/}"
        dirpkg="${rel%%/*}"

        apk="$(mktemp -t appstore-reindex).apk"
        gsutil -q cp "$obj" "$apk" || { echo "  ! falha baixando $rel" >&2; rm -f "$apk"; continue; }

        badging="$("$BT/aapt2" dump badging "$apk" 2>/dev/null)" || { rm -f "$apk"; continue; }
        pkg="$(echo "$badging" | sed -n "s/^package: name='\([^']*\)'.*/\1/p" | head -1)"
        vcode="$(echo "$badging" | sed -n "s/^package: name='[^']*' versionCode='\([^']*\)'.*/\1/p" | head -1)"
        vname="$(echo "$badging" | sed -n "s/^package: name='[^']*' versionCode='[^']*' versionName='\([^']*\)'.*/\1/p" | head -1)"
        label="$(echo "$badging" | sed -n "s/^application-label:'\([^']*\)'.*/\1/p" | head -1)"
        sha="$(shasum -a 256 "$apk" | awk '{print $1}')"
        rm -f "$apk"
        [ -n "$pkg" ] && [ -n "$vcode" ] && [ -n "$vname" ] || { echo "  ! badging ilegível em $rel" >&2; continue; }
        [ "$pkg" = "$dirpkg" ] || echo "  ! $rel: package do APK ($pkg) difere do diretório ($dirpkg)" >&2
        [ -n "$label" ] || label="$pkg"

        PKG="$pkg" LABEL="$label" VNAME="$vname" VCODE="$vcode" \
        REMOTE="$rel" SIZE="$size" SHA="$sha" TS="$date" \
        python3 -c 'import json,os; print(json.dumps({"package":os.environ["PKG"],"name":os.environ["LABEL"],"ver":{"versionName":os.environ["VNAME"],"versionCode":int(os.environ["VCODE"]),"apk":os.environ["REMOTE"],"sizeBytes":int(os.environ["SIZE"]),"sha256":os.environ["SHA"],"publishedAt":os.environ["TS"]}}))' >> "$lines"
        echo "  + $pkg $vname (vc$vcode)"
    done

    LINES="$lines" BASE_URL="$BASE_URL" \
    python3 - "$tmp" <<'PY'
import json, os, sys, datetime

path = sys.argv[1]
try:
    idx = json.load(open(path))
except Exception:
    idx = {"schema": 1, "apps": []}

idx["schema"] = 1
idx["generatedAt"] = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
idx["baseUrl"] = os.environ["BASE_URL"]
apps = idx.setdefault("apps", [])

for line in open(os.environ["LINES"]):
    line = line.strip()
    if not line:
        continue
    rec = json.loads(line)
    ver = rec["ver"]
    cur = next((a for a in apps if a.get("package") == rec["package"]), None)
    if cur is None:
        cur = {"package": rec["package"], "name": rec["name"], "versions": []}
        apps.append(cur)
    cur["name"] = rec["name"]
    versions = cur.get("versions") or []
    if not versions and cur.get("latest"):
        versions.append(cur["latest"])
    versions = [v for v in versions if v.get("versionCode") != ver["versionCode"]]
    versions.append(ver)
    versions.sort(key=lambda v: -v["versionCode"])
    cur["versions"] = versions
    cur["latest"] = versions[0]

apps.sort(key=lambda a: a["package"])
json.dump(idx, open(path, "w"), indent=2, ensure_ascii=False)
PY

    upload_index "$tmp"
    rm -f "$tmp" "$lines"
}

case "${1:-}" in
    ""|-h|--help)
        echo "Uso: $0 <dir>... | <arquivo.apk|.apkm>... | all | reindex"; exit 1 ;;
    reindex)
        reindex ;;
    all)
        for d in "$ROOT"/*/build.sh; do
            publish_one "$(basename "$(dirname "$d")")"
        done ;;
    *)
        for f in "$@"; do
            if [ -f "$f" ] && [[ "$f" == *.apk || "$f" == *.apkm ]]; then
                publish_apk "$f"
            else
                [ -f "$ROOT/$f/build.sh" ] || { echo "ERRO: $f sem build.sh e não é .apk/.apkm"; exit 1; }
                publish_one "$f"
            fi
        done ;;
esac

echo ""
echo "index: $BASE_URL/index.json"
