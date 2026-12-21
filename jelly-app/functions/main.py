"""Jelly — Cloud Functions para o backend Geely.

O servidor detém a sessão Geely (token cidpsso + cert mTLS provisionado);
os apps falam só com Firebase (callables + Firestore + FCM).

Callables:
  geelyRequestOtp   {email, country?}              → {challengeId}
  geelyVerifyOtp    {challengeId, otp}             → {accountId, vehicles}
  geelyCommand      {vin, serviceId, command, params?, duration?, latest?}
  geelyRefresh      {vin}                          → status fresco
  geelyShare        {accountId, email}             (owner only)
  geelyUnshare      {accountId, uid}               (owner only)

Scheduled:
  pollVehicles  a cada 5 min: status → Firestore → diffs → FCM
"""

from __future__ import annotations

import os
import re
import tempfile
import time

from firebase_admin import auth, firestore, initialize_app, messaging
from firebase_functions import https_fn, options, scheduler_fn

# Deploy region — your choice, set JELLY_FUNCTIONS_REGION in functions/.env
_REGION = os.environ.get("JELLY_FUNCTIONS_REGION", "us-central1")
from google.cloud.firestore_v1 import SERVER_TIMESTAMP

from geely_client import api, const
import store

initialize_app()

_db = None


def db():
    global _db
    if _db is None:
        _db = firestore.client()
    return _db


# --------------------------------------------------------------------------
# helpers
# --------------------------------------------------------------------------

_EMAIL_RE = re.compile(r"^[^@\s]+@[^@\s]+\.[^@\s]+$")


def _unwrap(v):
    """Cliente Android serializa int64/bool como wrapper protobuf
    ({"@type": ".../Int64Value", "value": "60"}) — volta pro escalar."""
    if isinstance(v, dict) and "@type" in v and "value" in v:
        return v["value"]
    return v

# serviceIds aceitos (dialeto intl/NA + catálogo EU da comunidade)
ALLOWED_SERVICE_IDS = frozenset({
    "RHL", "RDU", "RDL", "RTU", "RLU", "RCE", "RWS", "RCS", "PAI",
    "RDL_2", "RDU_2", "RCE_2", "RWS_2", "RCC_2",
})

# chaves de serviceParameters permitidas por serviceId
ALLOWED_PARAM_KEYS = {
    "RHL": {"rhl"}, "RCE": {"rce"}, "RWS": {"rws"},
    "RCE_2": {"rce.temp"}, "RWS_2": {"rws"}, "RCC_2": {"rcc"},
    "RDU": set(), "RDL": set(), "RTU": set(), "RCS": set(), "PAI": set(),
    "RLU": {"operation", "rlu.target"},
    # dialeto _2 verificado no carro: RDL_2/RDU_2 {door:all}, RDU_2 {target:*}
    "RDL_2": {"door"}, "RDU_2": {"door", "target"},
}

OTP_MIN_INTERVAL_SEC = 60
CHALLENGE_TTL_SEC = 15 * 60
CHALLENGE_MAX_ATTEMPTS = 5
REFRESH_MIN_INTERVAL_SEC = 15


def _uid(req: https_fn.CallableRequest) -> str:
    if req.auth is None:
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.UNAUTHENTICATED, "login necessário")
    return req.auth.uid


def _member_vehicle_or_403(uid: str, vin: str) -> tuple[dict, dict]:
    vdoc = db().collection("vehicles").document(vin).get()
    if not vdoc.exists:
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.NOT_FOUND, "veículo não encontrado")
    v = vdoc.to_dict()
    if uid not in store.member_uids(v):
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.PERMISSION_DENIED, "sem acesso ao veículo")
    return vdoc.to_dict(), v


def _account_or_403(uid: str, account_id: str, owner_only: bool = False) -> dict:
    doc = db().collection("geelyAccounts").document(account_id).get()
    if not doc.exists:
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.NOT_FOUND, "conta Geely não encontrada")
    a = doc.to_dict()
    if owner_only and a.get("ownerUid") != uid:
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.PERMISSION_DENIED, "só o dono pode")
    if uid not in store.member_uids(a):
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.PERMISSION_DENIED, "sem acesso")
    return a


def _log_event(account_id: str, vin: str | None, kind: str, payload: dict) -> None:
    db().collection("geelyEvents").add({
        "accountId": account_id, "vin": vin, "type": kind,
        "payload": payload, "ts": SERVER_TIMESTAMP,
    })


def _public_vehicle(car: dict, region: str) -> dict:
    return {
        "vin": car.get("vin"),
        # API devolve nickname "My E22H-G" + model/modelCode "E22H-G"
        "nickname": (car.get("nickname") or car.get("vehicleNickname")
                     or car.get("model") or car.get("modelCode")
                     or car.get("series") or "Geely"),
        "series": car.get("series") or car.get("vehicleSeries") or "",
        "modelCode": car.get("modelCode") or car.get("model")
                     or car.get("vehicleModel") or "",
        "region": region,
    }


# --------------------------------------------------------------------------
# Fluxo OTP → provisioning
# --------------------------------------------------------------------------

@https_fn.on_call(timeout_sec=180, memory=options.MemoryOption.GB_1,
                 region=_REGION)
def geely_request_otp(req: https_fn.CallableRequest) -> dict:
    uid = _uid(req)
    email = (req.data.get("email") or "").strip().lower()
    country = (req.data.get("country") or "BR").strip().upper()
    if not _EMAIL_RE.match(email):
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.INVALID_ARGUMENT, "e-mail inválido")

    # rate limit: 1 OTP por minuto por uid
    rl = db().collection("rateLimits").document(uid)
    rl_doc = rl.get()
    last = (rl_doc.to_dict() or {}).get("lastOtpAt") if rl_doc.exists else None
    if last is not None and time.time() - last.timestamp() < OTP_MIN_INTERVAL_SEC:
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.RESOURCE_EXHAUSTED,
            "aguarde antes de pedir outro código")
    rl.set({"lastOtpAt": SERVER_TIMESTAMP}, merge=True)

    proof = None
    if req.data.get("passToken") and req.data.get("lotNumber"):
        proof = {k: req.data[k] for k in
                 ("passToken", "lotNumber", "captchaOutput", "genTime")}
    try:
        resp = api.cidpsso_send_otp(email, country_code=country, proof=proof)
    except api.captcha_mod.GeelyCaptchaRequiredError as e:
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.FAILED_PRECONDITION, str(e)) from e
    if not (resp.get("success") or resp.get("code") == 10000000):
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.FAILED_PRECONDITION,
            "a Geely recusou o envio do código")

    ref = db().collection("otpChallenges").document()
    ref.set({
        "uid": uid, "email": email, "country": country,
        "createdAt": SERVER_TIMESTAMP,
    })
    return {"challengeId": ref.id}


@https_fn.on_call(timeout_sec=300, memory=options.MemoryOption.GB_1,
                 region=_REGION)
def geely_verify_otp(req: https_fn.CallableRequest) -> dict:
    uid = _uid(req)
    ch_id = req.data.get("challengeId") or ""
    otp = str(req.data.get("otp") or "").strip()
    if not ch_id or not otp:
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.INVALID_ARGUMENT, "challengeId/otp")

    ch = db().collection("otpChallenges").document(ch_id).get()
    if not ch.exists:
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.NOT_FOUND, "challenge expirado")
    chd = ch.to_dict()
    if chd.get("uid") != uid:
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.PERMISSION_DENIED, "challenge de outro usuário")
    created = chd.get("createdAt")
    if created is not None and time.time() - created.timestamp() > CHALLENGE_TTL_SEC:
        ch.reference.delete()
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.DEADLINE_EXCEEDED,
            "challenge expirado — peça outro código")
    attempts = int(chd.get("attempts") or 0)
    if attempts >= CHALLENGE_MAX_ATTEMPTS:
        ch.reference.delete()
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.RESOURCE_EXHAUSTED,
            "tentativas esgotadas — peça outro código")
    ch.reference.update({"attempts": attempts + 1})

    login = api.cidpsso_login(chd["email"], otp, chd.get("country") or "BR")
    data = login.get("data") or {}
    token, user_id = data.get("token"), data.get("userId")
    if not token or not user_id:
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.PERMISSION_DENIED,
            "código inválido ou expirado")

    cars = api.list_vehicles(token, user_id, chd.get("country") or "BR")
    if not cars:
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.FAILED_PRECONDITION,
            "nenhum veículo nesta conta Geely")

    # Re-auth: reusa o doc se o mesmo owner refaz login na mesma conta.
    # Dedup global por geelyEmail — uma conta Geely só pode ter um dono aqui.
    same_email = (db().collection("geelyAccounts")
                  .where("geelyEmail", "==", chd["email"])
                  .limit(2).get())
    existing = [d for d in same_email if d.to_dict().get("ownerUid") == uid]
    if same_email and not existing:
        ch.reference.delete()
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.ALREADY_EXISTS,
            "essa conta Geely já está vinculada por outro usuário — "
            "peça ao dono para compartilhar")
    if existing:
        acc_ref = existing[0].reference
        member_uids = store.member_uids(existing[0].to_dict())
        # limpa needsReauth — acabamos de provisionar credenciais novas
        acc_ref.update({"status": firestore.DELETE_FIELD})
    else:
        acc_ref = db().collection("geelyAccounts").document()
        member_uids = [uid]
        acc_ref.set({
            "ownerUid": uid,
            "ownerEmail": (req.auth.token or {}).get("email"),
            "geelyEmail": chd["email"],
            "country": chd.get("country") or "BR",
            "memberUids": member_uids,
            "createdAt": SERVER_TIMESTAMP,
        })

    vehicles_out = []
    failed = []
    for car in cars:
        vin = car.get("vin")
        if not vin:
            continue
        region = const.resolve_vehicle_region(car) or const.DEFAULT_REGION
        if region in const.UNSUPPORTED_REGIONS or region in const.LOCAL_KEY_REGIONS:
            failed.append({"vin": vin, "reason": f"região {region} não suportada"})
            continue
        try:
            backend = const.region_config(region)
            tmpdir = tempfile.mkdtemp(prefix="jelly-cert-")
            cert_path = os.path.join(tmpdir, "cert.pem")
            key_path = os.path.join(tmpdir, "key.pem")
            api.provision_user_cert(
                app_id=backend["app_id"], app_secret=backend["app_secret"],
                user_id=user_id, cidpsso_token=token,
                cert_out_path=cert_path, key_out_path=key_path,
                cert_host=backend["cert_host"])
            with open(cert_path) as f:
                cert_pem = f.read()
            with open(key_path) as f:
                key_pem = f.read()
        except Exception as e:  # provisionamento por-carro não derruba o resto
            failed.append({"vin": vin, "reason": str(e)[:200]})
            continue

        store.save_secrets(acc_ref.id, {
            "userToken": token,
            "userId": user_id,
            "region": region,
            "certPem": cert_pem,
            "keyPem": key_pem,
            "clientId": const.CLIENT_ID,
            "geelyEmail": chd["email"],
            "provisionedAt": SERVER_TIMESTAMP,
        })

        pub = _public_vehicle(car, region)
        pub.update({
            "accountId": acc_ref.id,
            "memberUids": member_uids,
            "linkedAt": SERVER_TIMESTAMP,
        })
        db().collection("vehicles").document(vin).set(pub, merge=True)
        # sem o sentinel — não serializa pro JSON do callable
        vehicles_out.append({k: v for k, v in pub.items() if k != "linkedAt"})

    ch.reference.delete()
    if not vehicles_out:
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.FAILED_PRECONDITION,
            "nenhum veículo pôde ser provisionado: "
            + "; ".join(f'{f["vin"]} {f["reason"]}' for f in failed))
    _log_event(acc_ref.id, None, "account_linked",
               {"vehicles": [v["vin"] for v in vehicles_out],
                "failed": failed})
    return {"accountId": acc_ref.id, "vehicles": vehicles_out,
            "failedVehicles": failed}


# --------------------------------------------------------------------------
# Comandos
# --------------------------------------------------------------------------

@https_fn.on_call(timeout_sec=90, region=_REGION)
def geely_command(req: https_fn.CallableRequest) -> dict:
    uid = _uid(req)
    vin = (req.data.get("vin") or "").strip().upper()
    service_id = (req.data.get("serviceId") or "").strip()
    command = (req.data.get("command") or "start").strip().lower()
    params = req.data.get("params") or []
    try:
        duration = int(_unwrap(req.data.get("duration")) or 0)
    except (TypeError, ValueError):
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.INVALID_ARGUMENT,
            "duration inválido") from None
    latest = bool(_unwrap(req.data.get("latest")))
    params = [{**p, "value": str(_unwrap(p.get("value")))}
              if isinstance(p, dict) else p for p in params]

    if service_id not in ALLOWED_SERVICE_IDS:
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.INVALID_ARGUMENT, "serviceId inválido")
    if command not in ("start", "stop"):
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.INVALID_ARGUMENT, "command inválido")
    if not isinstance(params, list) or any(
            not isinstance(p, dict) or "key" not in p or "value" not in p
            or not isinstance(p["key"], str) or not isinstance(p["value"], str)
            for p in params):
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.INVALID_ARGUMENT, "params inválidos")
    allowed_keys = ALLOWED_PARAM_KEYS.get(service_id, set())
    if any(p["key"] not in allowed_keys for p in params):
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.INVALID_ARGUMENT,
            f"param key não permitida para {service_id}")
    if duration < 0 or duration > 3600:
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.INVALID_ARGUMENT, "duration fora do range")

    vdoc, _ = _member_vehicle_or_403(uid, vin)
    client = store.build_client(vdoc["accountId"], vin, vdoc)

    try:
        result = client.control(service_id, params, command, duration,
                                latest=latest)
    except api.GeelyAuthError as e:
        db().collection("geelyAccounts").document(vdoc["accountId"]).update(
            {"status": "needsReauth"})
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.UNAUTHENTICATED,
            "sessão Geely expirada — refaça o login") from e
    except api.GeelyControlError as e:
        _log_event(vdoc["accountId"], vin, "command", {
            "serviceId": service_id, "command": command,
            "params": params, "ok": False, "error": str(e)[:200],
        })
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.FAILED_PRECONDITION,
            f"Geely recusou o comando: {e}") from e

    if service_id == "RCE" and command == "start":
        rce = next((p["value"] for p in params if p["key"] == "rce"), None)
        patch = {"status.preClimateActive": True,
                 "status.acSetpointAt": firestore.SERVER_TIMESTAMP}
        if rce is not None:
            try:
                patch["status.acSetpoint"] = int(rce)
            except ValueError:
                pass
        db().collection("vehicles").document(vin).update(patch)

    # Pós-comando: o carro executa em ~2s (observado) e republica o status —
    # a prova de execução é o updateTime avançar. Poll adaptativo a cada ~2s
    # até mudar (máx ~20s): feedback rápido quando o carro responde logo,
    # sem fixar 10s pra todo comando. Mesma técnica do geely-connect (polls
    # agendados após fire_control), só que guiado pelo updateTime.
    prev_ut = str(((vdoc.get("status") or {}).get("updateTime")) or "")
    status_changed = False
    deadline = time.time() + 20
    while time.time() < deadline:
        time.sleep(2)
        try:
            flat = _poll_vehicle(vdoc["accountId"], vin, vdoc)
        except Exception:
            break  # refresh best-effort — o poller regular cobre
        if flat and str(flat.get("updateTime") or "") != prev_ut:
            status_changed = True
            break

    _log_event(vdoc["accountId"], vin, "command", {
        "serviceId": service_id, "command": command,
        "params": params, "ok": True, "duration": duration,
        "sessionId": result.get("sessionId"),
        "statusChanged": status_changed,
        "respData": result.get("data"),
    })
    return {"ok": True, "sessionId": result.get("sessionId"),
            "statusChanged": status_changed,
            "operationResult": ((result.get("data") or {})
                                .get("serviceResult") or {}).get("operationResult")}


@https_fn.on_call(timeout_sec=90, region=_REGION)
def geely_refresh(req: https_fn.CallableRequest) -> dict:
    uid = _uid(req)
    vin = (req.data.get("vin") or "").strip().upper()
    vdoc, _ = _member_vehicle_or_403(uid, vin)

    rl = db().collection("rateLimits").document(f"{uid}:{vin}")
    rl_doc = rl.get()
    last = (rl_doc.to_dict() or {}).get("lastRefreshAt") if rl_doc.exists else None
    if last is not None and time.time() - last.timestamp() < REFRESH_MIN_INTERVAL_SEC:
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.RESOURCE_EXHAUSTED,
            "aguarde antes de atualizar de novo")
    rl.set({"lastRefreshAt": SERVER_TIMESTAMP}, merge=True)

    status = _poll_vehicle(vdoc["accountId"], vin, vdoc)
    if status is None:
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.FAILED_PRECONDITION,
            "falha ao consultar a Geely")
    return {"status": status}


# --------------------------------------------------------------------------
# Compartilhamento
# --------------------------------------------------------------------------

@https_fn.on_call(region=_REGION)
def geely_share(req: https_fn.CallableRequest) -> dict:
    uid = _uid(req)
    account_id = req.data.get("accountId") or ""
    email = (req.data.get("email") or "").strip().lower()
    _account_or_403(uid, account_id, owner_only=True)
    if not _EMAIL_RE.match(email):
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.INVALID_ARGUMENT, "e-mail inválido")
    try:
        target = auth.get_user_by_email(email)
    except auth.UserNotFoundError:
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.NOT_FOUND,
            "esse e-mail ainda não entrou no app") from None

    _apply_share(account_id, target.uid, add=True)
    return {"ok": True, "sharedWith": email}


@https_fn.on_call(region=_REGION)
def geely_unshare(req: https_fn.CallableRequest) -> dict:
    uid = _uid(req)
    account_id = req.data.get("accountId") or ""
    target_uid = req.data.get("uid") or ""
    acc = _account_or_403(uid, account_id, owner_only=True)
    if target_uid == acc.get("ownerUid"):
        raise https_fn.HttpsError(
            https_fn.FunctionsErrorCode.INVALID_ARGUMENT,
            "não é possível remover o dono")
    _apply_share(account_id, target_uid, add=False)
    return {"ok": True}


def _apply_share(account_id: str, target_uid: str, add: bool) -> None:
    op = (firestore.ArrayUnion if add else firestore.ArrayRemove)
    batch = db().batch()
    batch.update(db().collection("geelyAccounts").document(account_id),
                 {"memberUids": op([target_uid])})
    for v in (db().collection("vehicles")
              .where("accountId", "==", account_id).stream()):
        batch.update(v.reference, {"memberUids": op([target_uid])})
    if not add:
        # membro removido não pode mais receber push dessa conta
        batch.delete(db().collection("geelyAccounts").document(account_id)
                     .collection("fcmTokens").document(target_uid))
    batch.commit()


# --------------------------------------------------------------------------
# Poller: status → Firestore → diffs → FCM
# --------------------------------------------------------------------------

def _flatten_status(status: dict) -> dict:
    """Campos relevantes p/ diff + mirror, do PlatformVehicleStatus."""
    vs = ((status.get("data") or {}).get("vehicleStatus")) or {}
    add = vs.get("additionalVehicleStatus") or {}
    basic = vs.get("basicVehicleStatus") or {}
    ds = add.get("drivingSafetyStatus") or {}
    cl = add.get("climateStatus") or {}
    ev = add.get("electricVehicleStatus") or {}
    maint = add.get("maintenanceStatus") or {}
    batt = maint.get("mainBatteryStatus") or {}
    out = {
        "updateTime": vs.get("updateTime"),
        "odometer": maint.get("odometer"),
        "distanceToEmpty": basic.get("distanceToEmpty"),
        "distanceToEmptyOnBattery": ev.get("distanceToEmptyOnBatteryOnly"),
        "chargeLevel": ev.get("chargeLevel"),
        "isCharging": _truthy(ev.get("isCharging")),
        "isPluggedIn": _truthy(ev.get("isPluggedIn")),
        "chargeSts": ev.get("chargeSts"),
        "chargerState": ev.get("chargerState"),
        "timeToFullyCharged": ev.get("timeToFullyCharged"),
        "battery12vSoc": batt.get("stateOfCharge"),
        "voltage": batt.get("voltage"),
        "position": basic.get("position"),
        "preClimateActive": _truthy(cl.get("preClimateActive")),
        "interiorTemp": cl.get("interiorTemp"),
        "exteriorTemp": cl.get("exteriorTemp"),
        # EX2 publica temp lixo (110-140) quando o flag é false — o consumidor
        # deve ignorar exteriorTemp nesse caso (geely-connect #24/#72).
        "exteriorTempValidity": _truthy(cl.get("exteriorTempValidity")),
        "doorLockStatus": _sides(ds, "doorLockStatus"),
        "doorOpenStatus": _sides(ds, "doorOpenStatus"),
        "winStatus": _sides(cl, "winStatus"),
        "trunkLockStatus": ds.get("trunkLockStatus"),
        "electricParkBrakeStatus": ds.get("electricParkBrakeStatus"),
        "engineState": basic.get("engineStatus"),
    }
    return {k: v for k, v in out.items() if v is not None}


def _truthy(v):
    """Normaliza 'true'/true → bool p/ diff e espelho consistentes."""
    if v is None:
        return None
    return str(v).lower() == "true"


def _sides(ds: dict, prefix: str) -> dict:
    """doorLockStatusDriver→driver, doorOpenStatusPassengerRear→passengerRear."""
    out = {}
    for k, v in ds.items():
        if k.startswith(prefix):
            side = k[len(prefix):]
            out[side[:1].lower() + side[1:]] = v
    return out


_EVENT_RULES = [
    # (campo, de→para, título)
    ("isCharging", False, True, "Carregamento iniciado"),
    ("isCharging", True, False, "Carregamento finalizado"),
    ("isPluggedIn", False, True, "Carregador conectado"),
    ("isPluggedIn", True, False, "Carregador desconectado"),
    ("preClimateActive", False, True, "Climatização ligada"),
    ("preClimateActive", True, False, "Climatização desligada"),
]


def _diff_events(prev: dict, cur: dict, nickname: str) -> list[dict]:
    events = []
    for field, old, new, title in _EVENT_RULES:
        if prev.get(field) == old and cur.get(field) == new:
            events.append({"title": title, "body": nickname})
    prev_doors = prev.get("doorOpenStatus") or {}
    cur_doors = cur.get("doorOpenStatus") or {}
    for side, label in (("driver", "motorista"), ("passenger", "passageiro"),
                        ("driverRear", "traseira motorista"),
                        ("passengerRear", "traseira passageiro")):
        if (str(prev_doors.get(side)) != str(cur_doors.get(side))
                and str(cur_doors.get(side)) == "1"):
            events.append({"title": f"Porta {label} aberta", "body": nickname})
    return events


def _notify(account_id: str, events: list[dict]) -> None:
    tokens = store.fcm_tokens(account_id)
    if not tokens or not events:
        return
    col = (db().collection("geelyAccounts").document(account_id)
           .collection("fcmTokens"))
    for ev in events:
        resp = messaging.send_each_for_multicast(messaging.MulticastMessage(
            tokens=tokens,
            notification=messaging.Notification(
                title=ev["title"], body=ev.get("body")),
        ))
        # poda tokens mortos
        for token, r in zip(tokens, resp.responses):
            code = getattr(r.exception, "code", None) if r.exception else None
            if code in ("UNREGISTERED", "SENDER_ID_MISMATCH"):
                for d in col.where("token", "==", token).stream():
                    d.reference.delete()


def _poll_vehicle(account_id: str, vin: str, vdoc: dict) -> dict | None:
    try:
        client = store.build_client(account_id, vin, vdoc)
        status = client.vehicle_status()
    except api.GeelyAuthError:
        db().collection("geelyAccounts").document(account_id).update(
            {"status": "needsReauth"})
        return None
    flat = _flatten_status(status)
    prev = vdoc.get("status") or {}
    nickname = vdoc.get("nickname") or vin[-4:]
    db().collection("vehicles").document(vin).set({
        "status": flat,
        "rawStatus": status.get("data"),
        "lastPollAt": SERVER_TIMESTAMP,
    }, merge=True)
    events = _diff_events(prev, flat, nickname)
    if events:
        for e in events:
            _log_event(account_id, vin, "vehicle_event", e)
        _notify(account_id, events)
    return flat


@scheduler_fn.on_schedule(schedule="*/5 * * * *", timeout_sec=540,
                          memory=options.MemoryOption.GB_1,
                          region=_REGION)
def poll_vehicles(event: scheduler_fn.ScheduledEvent) -> None:
    import logging
    for acc in db().collection("geelyAccounts").stream():
        a = acc.to_dict()
        if a.get("status") == "needsReauth":
            continue
        for v in (db().collection("vehicles")
                  .where("accountId", "==", acc.id).stream()):
            try:
                _poll_vehicle(acc.id, v.id, v.to_dict())
            except Exception:
                logging.exception("poll falhou para %s", v.id)
