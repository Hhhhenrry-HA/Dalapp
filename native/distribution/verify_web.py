"""Exercise the shipped Unix-socket gateway and the phone's management protocol on the disposable VM."""

import http.client
import json
from pathlib import Path
import secrets
import socket

import hostctl
import layout
import phone
import release as r


def forward(path, method, target, headers, body):
    # The browser and the protocol checks both go through the production gateway.
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as peer:
        peer.settimeout(15)
        peer.connect(str(path))
        client = http.client.HTTPConnection(headers["Host"])
        client.sock = peer
        client.request(method, target, body, {**headers, "X-Forwarded-Proto": "https"})
        with client.getresponse() as response:
            return response.status, response.getheaders(), response.read()


def check_portal(path, origin, frontend):
    headers = {"Host": origin.removeprefix("https://")}
    status, _, page = forward(path, "GET", "/", headers, None)
    r.require(status == 200 and f'name="dalapp-ui" content="{frontend}"'.encode() in page, "WEB_PAGE")
    for resource in ("app.js", "desk.css"):
        status, _, content = forward(path, "GET", f"/{frontend}/{resource}", headers, None)
        r.require(status == 200 and content, "WEB_ASSET")
    headers.update({"Content-Type": "application/json", "Origin": origin, "X-Dalapp-UI": frontend})
    for changed, expected in (({}, 200), ({"Origin": "https://other.invalid"}, 403),
                              ({"X-Dalapp-UI": "stale"}, 409)):
        status, _, body = forward(path, "POST", "/api/session", {**headers, **changed}, b"{}")
        r.require(status == expected and (status != 200 or json.loads(body) == {"ok": None}), "WEB_SESSION")


def verify(user, assistant, frontend, browser=None):
    secret = secrets.token_hex(32)

    def manage(method, **changes):
        with hostctl.management_lock(user):
            view = phone.inspect(user, secret)
            r.require(view["home"] == assistant["home"], "PHONE_HOME")
            req = {key: view[key] for key in ("home", "slot", "generation", "switch")}
            return phone.execute(user, dict(req, method=method, secret=secret, **changes), view, None)

    def admin(op, **fields):
        return manage("web-admin", data=dict(op=op, **fields))

    path = user / layout.ROOT / "web.sock"
    r.require(manage("authorize", replace=False)["authorized"], "PHONE_AUTHORIZATION")
    try:
        def enable(origin):
            status = admin("enable", url=origin, origin="")
            r.require(status["online"] and status["origin"] == origin
                      and Path(status["socket"]) == path, "WEB_ENABLE")
            check_portal(path, origin, frontend)

        if browser:
            browser(path, enable, admin)
        else:
            enable("https://dalapp.invalid")
        disabled = admin("disable", origin=admin("list")["origin"])
        r.require(not disabled["origin"] and not disabled["sessions"], "WEB_DISABLE")
    finally:
        manage("revoke")
    r.require(not manage("inspect")["linked"], "PHONE_REVOKE")
