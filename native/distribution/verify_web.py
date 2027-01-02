"""Exercise the shipped Unix-socket gateway and the phone's management protocol on the disposable VM."""

import http.client
import json
from pathlib import Path
import secrets
import socket

import layout
import user_service as system
from linux_runtime import invoke, private_file, verified_slot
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
    for resource in ("app.js", "desk.css", "generated/web.js"):
        status, metadata, content = forward(path, "GET", f"/{frontend}/{resource}", headers, None)
        kind = dict((key.lower(), value) for key, value in metadata).get("content-type", "")
        expected_type = "text/css" if resource.endswith(".css") else "text/javascript"
        r.require(status == 200 and content and kind.split(";")[0] == expected_type, "WEB_ASSET")
    for rejected in ("/stale/app.js", f"/{frontend}/generated/web.ts", "/manifest.json"):
        status, _, _ = forward(path, "GET", rejected, headers, None)
        r.require(status == 404, "WEB_UNLISTED_ASSET")
    headers.update({"Content-Type": "application/json", "Origin": origin, "X-Dalapp-UI": frontend})
    for changed, expected in (({}, 200), ({"Origin": "https://other.invalid"}, 403),
                              ({"X-Dalapp-UI": "stale"}, 409)):
        status, _, body = forward(path, "POST", "/api/session", {**headers, **changed}, b"{}")
        r.require(status == expected and (status != 200 or json.loads(body) == {"ok": None}), "WEB_SESSION")


def verify(user, assistant, frontend, browser=None):
    secret = secrets.token_hex(32)
    token = system.managed_unit(user / layout.UNIT_DIR / layout.UNIT)
    program = verified_slot(user, token)
    raw = private_file(program.parent / r.MANIFEST, r.MAX_MANIFEST, 0o600)
    pin = r.digest(raw)

    def exchange(method, **fields):
        packet = raw + r.canonical(dict(fields, method=method, secret=secret))
        out = invoke("phone", program, "phone", pin, payload=packet, timeout=120, allowed=(0, 20))
        greeting, line = out.stdout.splitlines()
        reply = json.loads(line)
        r.require(greeting == f"dalapp {pin}".encode() and reply["status"] == "ok", "PHONE_CHANNEL")
        return reply["value"]

    def manage(method, **changes):
        view = exchange("inspect")
        r.require(view["home"] == assistant["home"], "PHONE_HOME")
        if method == "inspect":
            return view
        req = {key: view[key] for key in ("home", "slot", "generation", "switch")}
        return exchange(method, **req, **changes)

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
