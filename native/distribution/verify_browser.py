"""Hosted x64 joint run only. Use installed Chrome with a throwaway loopback TLS proxy."""

from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import os
from pathlib import Path
import ssl
import subprocess
import tempfile
from threading import Thread

from playwright.sync_api import sync_playwright, expect

import release as r
from verify_web import forward


@contextmanager
def site(path):
    class Proxy(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass  # No cookies, bodies, QR or URLs in the workflow log.

        def handle_page(self):
            if self.headers.get("Host") != address or not self.path.startswith("/"):
                self.send_error(403)
                return
            size = int(self.headers.get("Content-Length", "0"))
            if not 0 <= size <= 1 << 20:
                self.send_error(413)
                return
            # Keep origin, cookies, grant and UI headers supplied by Chrome.
            headers = {k: v for k, v in self.headers.items() if k.lower() not in
                       ("host", "connection", "x-forwarded-proto", "transfer-encoding")}
            headers["Host"] = address
            status, fields, data = forward(path, self.command, self.path, headers, self.rfile.read(size))
            self.send_response_only(status)
            for name, value in fields:
                self.send_header(name, value)
            self.end_headers()
            self.wfile.write(data)

        do_GET = handle_page
        do_POST = handle_page

    with tempfile.TemporaryDirectory() as tmp, ThreadingHTTPServer(("127.0.0.1", 0), Proxy) as proxy:
        address = f"127.0.0.1:{proxy.server_port}"
        pem = Path(tmp) / "site.pem"
        key = Path(tmp) / "key.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                        "-subj", "/CN=127.0.0.1", "-addext", "subjectAltName=IP:127.0.0.1",
                        "-keyout", key, "-out", pem], stderr=subprocess.PIPE, check=True)
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(pem, key)
        proxy.socket = tls.wrap_socket(proxy.socket, server_side=True)
        thread = Thread(target=proxy.serve_forever)
        thread.start()
        try:
            yield f"https://{address}"
        finally:
            proxy.shutdown()
            thread.join()


def scan(canvas):
    # The same ZXing core as the native UI, operating on the visible QR only.
    program = Path(__file__).with_name("Scan.java")
    jar = Path(os.environ["RUNNER_TEMP"]) / "zxing.jar"
    decoded = subprocess.run(["java", "-Djava.awt.headless=true", "-cp", jar, program],
                             input=canvas.screenshot(), stdout=subprocess.PIPE, timeout=20, check=True)
    return decoded.stdout.decode("ascii")


def journey(ctl, assistant, path, enable, admin):
    with site(path) as origin, tempfile.TemporaryDirectory() as profile, sync_playwright() as engine:
        enable(origin)
        errors = []
        draft = "离线恢复样本"

        @contextmanager
        def window():
            # Only this synthetic origin is accessible to the isolated profile.
            context = engine.chromium.launch_persistent_context(
                profile, channel="chrome", headless=True, ignore_https_errors=True,
                viewport={"width": 1280, "height": 800}, service_workers="block", locale="zh-CN")
            try:
                context.route("**/*", lambda route: route.continue_() if
                              route.request.url.startswith(origin + "/") else route.abort())
                page = context.new_page()
                page.on("pageerror", lambda _: errors.append("WEB_SCRIPT"))
                page.goto(origin, wait_until="domcontentloaded")
                yield page
            finally:
                context.close()

        with window() as page:
            page.locator("#authButton").click()
            code = scan(page.locator("#scan"))
            request = admin("scan", origin=origin, code=code)
            r.require(page.locator("#login strong").inner_text() == request["check"], "WEB_CHECK")
            rights = dict(assistants=[assistant["assistant"]], send=True, stop=False, files=False,
                          write=False, review=False, groups=False, tasks=False)
            status = admin("approve", origin=origin, code=code, rights=rights)
            grant, = status["sessions"]
            r.require(grant["rights"] == rights, "WEB_SCOPE")
            page.locator('#roster [data-do="select"]').click()
            page.locator("#text").fill(draft)
            expect(page.locator("#text")).to_have_value(draft)
            page.screenshot(path=Path(os.environ["RUNNER_TEMP"]) / "web-chat.png",
                            scale="css", animations="disabled")
        r.require(ctl("restart")["home"] == assistant["home"], "WEB_HOME")
        with window() as page:
            expect(page.locator("#text")).to_have_value(draft, timeout=15000)
            page.set_viewport_size({"width": 580, "height": 760})
            page.screenshot(path=Path(os.environ["RUNNER_TEMP"]) / "web-reopened.png",
                            scale="css", animations="disabled")
            r.require(not admin("revoke", origin=origin, id=grant["id"])["sessions"], "WEB_REVOKE")
            expect(page.locator("#app")).to_be_hidden(timeout=40000)
            expect(page.locator("#authButton")).to_be_visible()
            expect(page.locator("#text")).to_have_value("")
            page.reload()
            expect(page.locator("#authButton")).to_be_visible()
            expect(page.locator("#app")).to_be_hidden()
        r.require(not errors, "WEB_SCRIPT")
