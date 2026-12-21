"""Captcha provider for the Geely login gateway.

Sending the OTP e-mail requires a GeeTest proof. This package ships no
automated solver: by default `solve()` raises GeelyCaptchaRequiredError
and the caller asks the user to solve the challenge and pass the proof
fields (passToken, lotNumber, captchaOutput, genTime).

An installation may plug in its own solver by setting
GEELY_CAPTCHA_PROVIDER=solver and providing a `geetest_solver` module
with a `solve(verbose) -> dict` function in this package's directory
(the file path is gitignored). The proof contract is the dict the
GeeTest /verify endpoint returns on success.
"""
from __future__ import annotations

import os


class GeelyCaptchaRequiredError(Exception):
    """No captcha proof was supplied and no solver is configured."""


def solve() -> dict:
    """Return a GeeTest /verify response dict holding the proof fields."""
    if os.environ.get("GEELY_CAPTCHA_PROVIDER", "manual").lower() == "solver":
        try:
            from . import geetest_solver
        except ImportError as e:
            raise GeelyCaptchaRequiredError(
                "GEELY_CAPTCHA_PROVIDER=solver but no geetest_solver module "
                "is installed; supply the proof fields manually instead"
            ) from e
        return geetest_solver.solve(verbose=False)
    raise GeelyCaptchaRequiredError(
        "a GeeTest proof is required: solve the captcha and pass "
        "passToken, lotNumber, captchaOutput and genTime")
