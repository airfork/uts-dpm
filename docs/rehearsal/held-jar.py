"""Smoke-test the packaged held startup. No external service arguments."""
from http.client import HTTPConnection
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import tempfile
import time

from drill import ACK, Cluster, ROOT, equal, run
from observed import ALL, seed, verify


def check(pg, jar, directory):
    pg.ready()
    pg.execute("createdb", "-U", "postgres", "legacy")
    seed(pg)
    baseline = pg.schema("legacy"), pg.facts("legacy", ALL), pg.sequences("legacy"), pg.scope("legacy")
    pg.install("legacy", "synthetic upgrade", *ACK)
    verify(pg, "legacy", baseline, upgraded=True)
    port = run("docker", "port", pg.id, "5432/tcp")
    equal("docker bind", port.split(":")[0], "127.0.0.1")
    env = {
        "HOME": directory, "PATH": os.environ["PATH"],
        "SPRING_DATASOURCE_URL": f"jdbc:postgresql://{port}/legacy",
        "SPRING_DATASOURCE_USERNAME": "postgres", "SPRING_DATASOURCE_PASSWORD": pg.password,
        "SPRING_PROFILES_ACTIVE": "prod", "SPRING_DOCKER_COMPOSE_ENABLED": "false",
        "SPRING_SQL_INIT_MODE": "never", "SERVER_ADDRESS": "127.0.0.1", "SERVER_PORT": "0",
        "APP_W2WUSER": "fixture", "APP_W2WPASS": "fixture", "APP_W2WKEY": "fixture",
        "APP_MAILGUNKEY": "fixture", "APP_JWT_SECRET": secrets.token_hex(32),
        "APP_EMAIL_DOMAIN": "example.invalid", "APP_EMAIL_FROM": "test@example.invalid",
        "APP_BASEURL": "http://localhost:4200", "LOGGING_LEVEL_ROOT": "INFO"
    }
    java = Path(os.environ["JAVA_HOME"]) / "bin/java"
    out = Path(directory) / "startup.log"
    with out.open("w") as log:
        app = subprocess.Popen([java, "-jar", jar], cwd=directory, env=env,
                               stdout=log, stderr=subprocess.STDOUT)
        try:
            for _ in range(240):
                content = out.read_text()
                found = re.search(r"Tomcat started on port (\d+) ", content)
                if found and "Started UtsDpmBackendApplication" in content:
                    break
                if app.poll() is not None:
                    errors = [s for s in content.splitlines() if "Caused by:" in s or "ERROR" in s]
                    raise RuntimeError("Synthetic startup failed " + "\n".join(errors[-3:]))
                time.sleep(.25)
            else:
                raise RuntimeError("Timed out starting local JAR")
            for method, path in (("GET", "/api/dpms/queue"), ("POST", "/api/auth/login"),
                                 ("OPTIONS", "/api/users"), ("GET", "/")):
                client = HTTPConnection("127.0.0.1", int(found[1]), timeout=4)
                try:
                    client.request(method, path)
                    response = client.getresponse()
                    equal(f"held {method} {path} returned {response.status}", response.status, 503)
                    equal("cache", response.getheader("Cache-Control"), "no-store")
                    equal("no body", response.read(), b"")
                finally:
                    client.close()
        finally:
            if app.poll() is None:
                app.terminate()
                try:
                    app.wait(15)
                except subprocess.TimeoutExpired:
                    app.kill()
                    app.wait()
    verify(pg, "legacy", baseline, upgraded=True)
    print("PASS packaged prod profile on upgraded database, no release switch, 503 and no-store")


class LocalDatabase(Cluster):
    def __init__(self):
        self.password = secrets.token_hex(24)
        self.id = run("docker", "run", "--pull", "never", "-d", "--rm",
                      "-p", "127.0.0.1::5432", "-e", "POSTGRES_PASSWORD=" + self.password, "postgres:17")


if __name__ == "__main__":
    if sys.argv[1:]:
        raise SystemExit("No target arguments accepted")
    jar, = (ROOT / "target").glob("uts-dpm-*.jar")
    with tempfile.TemporaryDirectory() as directory:
        database = LocalDatabase()
        try:
            check(database, jar, directory)
        finally:
            run("docker", "stop", database.id)
