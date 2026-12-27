"""Launch fresh, loopback-only PushWeave instances and synthetic users per run."""
import argparse
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess as sp
import tempfile
import time
import urllib.request

parser = argparse.ArgumentParser()
parser.add_argument("--jar", type=Path, default=Path("target/pushweave-0.1.0.jar"))
parser.add_argument("--client", type=Path, required=True)
parser.add_argument("--out", type=Path, required=True)
parser.add_argument("--source-start", type=int, default=0, help="first local source port, 0 for OS default")
parser.add_argument("--rounds", type=int, default=10)
parser.add_argument("--hold", type=int, default=0, help="minimum seconds online before final rounds")
parser.add_argument("cases", nargs="+", help="memory:1000 redis:1000 ...")
args = parser.parse_args()
if not 1 <= args.rounds <= 40 or args.hold < 0:
    parser.error("expected 1..40 rounds and non-negative hold time")
if args.source_start and not 1024 <= args.source_start < 49152:
    parser.error("expected a source port between 1024 and 49151")
args.out.mkdir(parents=True, exist_ok=True)
http = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return str(sock.getsockname()[1])


def run(mode, count, work):
    if mode not in ("memory", "redis") or not 0 < count <= 32000:
        raise ValueError("expected memory:N or redis:N, 1 <= N <= 32000")
    tag = f"{mode}-{count}"
    print("Starting", tag, flush=True)
    nodes = 2 if mode == "redis" else 1
    directory = work / "users.json"
    users = {f"u{i}": {"companyId": "load", "deptId": "studio"} for i in range(count)}
    directory.write_text(json.dumps(users))
    keep = ("PATH", "JAVA_HOME", "HOME", "GOMAXPROCS", "TMPDIR")
    env = {k: v for k, v in os.environ.items() if k in keep}
    env.update(PUSHWEAVE_DIRECTORY=directory.as_uri(), PUSHWEAVE_ADMIN_KEY=secrets.token_hex(32),
               PUSHWEAVE_JWT_SECRET=secrets.token_hex(32), PUSHWEAVE_REDIS=str(nodes == 2).lower(),
               SPRING_DATA_REDIS_HOST="127.0.0.1", PUSHWEAVE_NAMESPACE="bench-" + secrets.token_hex(8),
               SERVER_ADDRESS="127.0.0.1")
    procs = {}
    peak = {}
    start_offset = time.time() - time.monotonic()

    def check_clock():
        # A suspended host can expire tokens and Redis leases mid-run.
        if abs(time.time() - time.monotonic() - start_offset) > 5:
            raise RuntimeError("host suspended or wall clock jumped, repeat this case")

    def launch(name, cmd, stdout=None):
        with (args.out / f"{tag}-{name}.log").open("x") as log:
            proc = sp.Popen(cmd, cwd=work, env=env, stderr=log, stdout=stdout or log)
        procs[name] = proc
        return proc

    def sample():
        check_clock()
        pids = ",".join(str(p.pid) for p in procs.values())
        rss = sp.check_output(["ps", "-o", "pid=,rss=", "-p", pids], text=True)
        values = dict(row.split() for row in rss.splitlines() if row.strip())
        for name, proc in procs.items():
            peak[name] = max(peak.get(name, 0), int(values.get(str(proc.pid), 0)) // 1024)
        if sum(peak.values()) > 4500:
            raise RuntimeError("stopping at local RSS budget")
        if any(p.poll() is not None for k, p in procs.items() if k != "client"):
            raise RuntimeError("service stopped, see logs")

    try:
        if nodes == 2:
            rp = port()
            env["SPRING_DATA_REDIS_PORT"] = rp
            launch("redis", [
                "redis-server", "--bind", "127.0.0.1", "--port", rp, "--save", "", "--appendonly", "no",
                "--dir", str(work), "--maxmemory", "512mb", "--maxmemory-policy", "noeviction",
            ])
            time.sleep(0.4)
            sample()
        ports = []
        for i in range(nodes):
            p = port()
            ports.append(p)
            launch(f"node{i+1}", [
                "java", "-Xms128m", "-Xmx1024m", "-XX:MaxDirectMemorySize=384m",
                "-jar", str(args.jar.resolve()), "--server.port=" + p,
            ])
            deadline = time.monotonic() + 90
            while True:
                if time.monotonic() > deadline:
                    raise TimeoutError("server startup")
                try:
                    with http.open(f"http://127.0.0.1:{p}/playground/config", timeout=2) as resp:
                        if json.load(resp)["demo"] is False:
                            break
                except OSError:
                    pass
                sample()
                time.sleep(0.4)
        result = work / "metrics.json"
        with result.open("w") as stream:
            client = launch("client", [
                str(args.client.resolve()), "-n", str(count), "-rounds", str(args.rounds),
                "-hold", f"{args.hold}s", "-source-start", str(args.source_start), *ports,
            ], stream)
        deadline = time.monotonic() + args.hold + 180 + 36 * (args.rounds + 3)
        while client.poll() is None:
            sample()
            if time.monotonic() > deadline:
                raise TimeoutError("client")
            time.sleep(1)
        check_clock()
        if client.returncode:
            raise RuntimeError("client failed, see logs")
        # Let the server drain connection-removal callbacks after the last close handshake.
        time.sleep(2)
        data = json.loads(result.read_text())
        data["peak_rss_mib"] = peak
        (args.out / f"{tag}.json").write_text(json.dumps(data, indent=2) + "\n")
        print(tag, data["ready"], data["end_live"], data["problems"], peak, flush=True)
        for phase in ("warmup", "serial", "burst"):
            if phase in data:
                v = data[phase]
                print(phase, v["received"], v["missing"], v["duplicates"], v["confirmed"],
                      v["delivery_ms"], flush=True)
    finally:
        for proc in reversed(list(procs.values())):
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=15)
                except sp.TimeoutExpired:
                    proc.kill()
                    proc.wait()


for case in args.cases:
    mode, n = case.split(":")
    with tempfile.TemporaryDirectory(prefix="pushweave-bench-") as folder:
        run(mode, int(n), Path(folder).resolve())
