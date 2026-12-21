"""Firestore helpers — credenciais server-only + factory do client Geely.

Layout:
  geelyAccounts/{accountId}            metadados + memberUids
  geelyAccounts/{id}/secrets/credentials  token/cert (rules negam cliente)
  geelyAccounts/{id}/fcmTokens/{uid}   tokens FCM dos membros
  vehicles/{vin}                     espelho de status + memberUids
  geelyEvents/{autoId}               histórico de comandos/eventos
"""

from __future__ import annotations

import hashlib
import os
import tempfile

from firebase_admin import firestore

from geely_client import api, const

SECRETS_DOC = "credentials"


def db():
    return firestore.client()


def _cert_paths(vin: str) -> tuple[str, str]:
    """Escreve o PEM do Firestore em /tmp (fs efêmero de function)."""
    d = os.path.join(tempfile.gettempdir(), "jelly", vin)
    os.makedirs(d, exist_ok=True)
    return os.path.join(d, "cert.pem"), os.path.join(d, "key.pem")


def load_secrets(account_id: str) -> dict:
    doc = (db().collection("geelyAccounts").document(account_id)
           .collection("secrets").document(SECRETS_DOC).get())
    if not doc.exists:
        raise api.GeelyAuthError("conta Geely sem credenciais provisionadas")
    return doc.to_dict()


def save_secrets(account_id: str, secrets: dict) -> None:
    (db().collection("geelyAccounts").document(account_id)
     .collection("secrets").document(SECRETS_DOC).set(secrets))


def build_client(account_id: str, vin: str, vehicle: dict | None = None) -> api.GeelyApi:
    """GeelyApi pronto para mTLS a partir do secrets doc."""
    s = load_secrets(account_id)
    backend = const.region_config(s["region"])
    cert_path, key_path = _cert_paths(vin)
    with open(cert_path, "w") as f:
        f.write(s["certPem"])
    with open(key_path, "w") as f:
        f.write(s["keyPem"])
    v = vehicle or {}
    return api.GeelyApi(
        app_id=backend["app_id"], app_secret=backend["app_secret"],
        user_id=s["userId"], vin=vin, cidpsso_token=s["userToken"],
        client_id=s.get("clientId") or const.CLIENT_ID,
        vehicle_series=v.get("series") or "",
        vehicle_model=v.get("modelCode") or "",
        device_id=device_id_for(s["userId"], vin),
        cert_path=cert_path, key_path=key_path,
        control_host=backend["control_host"],
        email=s.get("geelyEmail"))


def device_id_for(user_id: str, vin: str) -> str:
    """Derivado e estável (mesmo padrão do config_flow do geely-connect)."""
    return hashlib.md5(f"jelly:{user_id}:{vin}".encode()).hexdigest()


def member_uids(doc: dict) -> list[str]:
    return list(doc.get("memberUids") or [])


def fcm_tokens(account_id: str) -> list[str]:
    col = (db().collection("geelyAccounts").document(account_id)
           .collection("fcmTokens"))
    return [d.to_dict().get("token") for d in col.stream()
            if d.to_dict().get("token")]
