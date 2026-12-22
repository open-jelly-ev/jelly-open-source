# Apps Google na IHU629G (Android 9) via Morphe + MicroG-RE

A IHU não tem Google Play Services, e apps Google exigem GMS real. O
caminho que funciona é o mesmo usado pela comunidade de head units
Android: APK patchado com o [Morphe](https://github.com/MorpheApp/morphe-cli)
falando com o **MicroG-RE** (fork do GmsCore que os patches esperam).

Os binários **não ficam neste repo** (copyright do Google / dos autores).
Cada instalação gera o seu e publica no próprio bucket com
`./publish.sh arquivo.apk`.

## Pré-requisitos

- Java 21+ (o JBR embutido do Android Studio serve:
  `/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin`).
- `morphe-desktop.jar` (release do Morphe Desktop).
- Bundle de patches `.mpp` — ver cada app abaixo.
- APK original na versão testada pelo bundle — ex.: APKMirror.

## Google Maps (Android Automotive)

- Bundle: `fangkampanat/google-maps-automotive-patches`.
- APK original: **Google Maps (Android Automotive) `26.10.120003.E`**
  (versionCode `1068833413`, arm64-v8a). Outras versões não são
  testadas pelo bundle.

```bash
java -jar morphe-desktop.jar patch \
    --patches=patches.mpp \
    --ei=1 \
    --di=5 --di=6 --di=7 --di=8 --di=12 --di=20 \
    --striplibs=arm64-v8a \
    maps-original.apk -o maps-patched.apk
```

- `--ei=1` habilita o patch **"Android 9 (API 28)"** (desabilitado por
  padrão): baixa o minSdk para 28 e reroteia APIs que só existem no
  Android 10+ (~198 call sites). Sem ele o APK nem instala na IHU.
- `--di=5..20` desabilita os patches específicos de hardware BYD
  (bateria, sensores, GPS interval, flicker, tunnel arrow) — eles
  auto-detectam BYD e seriam inertes, mas remover reduz a superfície.
- `--striplibs=arm64-v8a` remove as libs x86_64 (~35 MB a menos).
- Listar patches/índices: `java -jar morphe-desktop.jar list-patches
  --patches=patches.mpp` (os índices podem mudar entre versões do
  bundle — conferir antes).

Resultado: `app.morphe.android.apps.maps.automotive` (instala lado a
lado com o Maps original), minSdk 28, assinado com a chave "Morphe"
default. É um app normal com launcher activity — aparece na Jelly
Store e vira painel hospedável no Jelly Cockpit.

## YouTube Music

- Bundle: `MorpheApp/morphe-patches` (oficial — o CLI resolve a URL do
  repo GitHub direto no `--patches=`).
- APK original: **YouTube Music `9.35.54`** (versionCode `93554240`),
  variante **APK** arm64-v8a / nodpi / Android 8.0+ (minSdk 26 — roda
  nativo no Android 9, não precisa de patch de API).
- Versões compatíveis: `java -jar morphe-desktop.jar list-versions
  --patches=https://github.com/MorpheApp/morphe-patches`.

```bash
java -jar morphe-desktop.jar patch \
    --patches=https://github.com/MorpheApp/morphe-patches \
    ytmusic-original.apk -o ytmusic-patched.apk
```

Os defaults já incluem **"GmsCore support"** (usa o MicroG-RE em vez
de Play Services) e os patches de UX (hide ads, downloads, crossfade…)
— cada um vira uma opção dentro do app. Resultado:
`app.morphe.android.apps.youtube.music`.

## YouTube

- Bundle: `MorpheApp/morphe-patches` (mesmo do YT Music).
- APK original: **YouTube `20.26.46`** (versionCode `1555445184`),
  variante **APK universal / nodpi / Android 8.0+** (minSdk 26).
  **Não** usar 21.x — o YouTube subiu o minSdk para Android 10 a
  partir da v21 e não existe patch de API-28 para ele. A 20.26.46 é a
  mais nova suportada pelos patches que ainda roda no Android 9.
  `list-versions` mostra as compatíveis; algumas features dos patches
  (cast sem ads, partes de captions) pedem 21.x e ficam degradadas.

```bash
java -jar morphe-desktop.jar patch \
    --patches=https://github.com/MorpheApp/morphe-patches \
    --striplibs=arm64-v8a \
    youtube-original.apk -o youtube-patched.apk
```

Resultado: `app.morphe.android.youtube` (~99 MB após o striplibs).

## MicroG-RE (obrigatório)

O Maps patchado fala com `app.revanced.android.gms` — **somente o
MicroG-RE funciona como provider**, não o microG upstream nem outros
forks.

```bash
# release 7.3.0, asset microg-7.3.0-icon-arm64-v8a.apk
curl -LO https://github.com/MorpheApp/MicroG-RE/releases/download/7.3.0/microg-7.3.0-icon-arm64-v8a.apk
```

Instalar/atualizar **antes** do Maps. Atenção: se já existir outro
fork microG instalado com chave de assinatura diferente, o `pm install`
falha — desinstale o antigo primeiro (`adb shell pm uninstall
app.revanced.android.gms`) e instale o MicroG-RE.

## Publicar na loja

```bash
LABEL="MicroG-RE"      ./publish.sh microg-7.3.0.apk
LABEL="Google Maps"    ./publish.sh maps-patched.apk
LABEL="YouTube Music"  ./publish.sh ytmusic-patched.apk
LABEL="YouTube"        ./publish.sh youtube-patched.apk
```

## Na central

1. Instalar MicroG-RE, abrir e **fazer login na conta Google**
   (ele tem ícone próprio no launcher). O mesmo login serve para todos
   os apps patchados.
2. Instalar os apps patchados pela Jelly Store.
3. Opcional: Google TTS for MicroG-RE para instruções de voz;
   "Cloud messaging" no MicroG-RE habilita "Enviar para o carro" do
   Maps do celular.
