#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

python3 -u - <<'PYTHON'
import json
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

SERVICE = "reader-service"
WAIT_LIMIT_SEC = 90

def run_cmd(args, check=True):
    return subprocess.run(args, check=check, capture_output=True, text=True).stdout.strip()

def get_gateway_base():
    cfg = json.loads(run_cmd(["docker", "compose", "config", "--format", "json"]))
    port = next(
        p["published"]
        for p in cfg["services"]["gateway-service"]["ports"]
        if p["target"] == 8080
    )
    return f"http://127.0.0.1:{port}"

def get_running_containers():
    out = run_cmd(["docker", "compose", "ps", "-q", SERVICE], check=False)
    ids = [line.strip()[:12] for line in out.splitlines() if line.strip()]
    running = []
    for cid in ids:
        state = run_cmd(
            ["docker", "inspect", "-f", "{{.State.Status}}", cid], check=False
        )
        if state == "running":
            running.append(cid)
    return running

def http_json(base, path, token=None, body=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    data = None if body is None else json.dumps(body).encode("utf-8")
    req = urllib.request.Request(base + path, data=data, headers=headers)
    with urllib.request.urlopen(req, timeout=10) as resp:
        instance = resp.headers.get("X-Service-Instance", "")
        payload = json.loads(resp.read().decode("utf-8"))
        return resp.status, instance, payload

def wait_for_request(base, path, token=None, body=None, expect_instance_not=None, label="request"):
    deadline = time.time() + WAIT_LIMIT_SEC
    last_err = None
    while time.time() < deadline:
        try:
            status, inst, payload = http_json(base, path, token=token, body=body)
            if expect_instance_not and inst == expect_instance_not:
                time.sleep(1)
                continue
            return status, inst, payload
        except Exception as exc:
            last_err = str(exc)
            time.sleep(1.5)
    raise RuntimeError(f"Timeout waiting for {label}: {last_err}")

def login_admin(base):
    _, _, data = wait_for_request(
        base,
        "/api/auth/login",
        body={"username": "admin", "password": "Admin@123456"},
        label="admin login",
    )
    return data["accessToken"]

base = get_gateway_base()
tag = "W12-" + uuid.uuid4().hex[:8]
print(f"=== Week 12 Scaling Verification (service={SERVICE}, gateway={base}, tag={tag}) ===")

# Stage 1: Single-instance baseline
print("\n[Stage 1] Single-instance baseline (scale=1)")
run_cmd(["docker", "compose", "up", "-d", "--scale", f"{SERVICE}=1", "--no-recreate"])
deadline = time.time() + WAIT_LIMIT_SEC
while time.time() < deadline:
    cids = get_running_containers()
    if len(cids) == 1:
        break
    time.sleep(1)
else:
    raise RuntimeError(f"Expected 1 running container for {SERVICE}, got {get_running_containers()}")

orig_cid = cids[0]
token = login_admin(base)
name_1 = f"扩容基线读者-{tag}"
_, inst_1, rec_1 = wait_for_request(
    base, "/api/readers", token=token, body={"name": name_1}, label="create baseline reader"
)
rec_1_id = rec_1["id"]
assert rec_1["name"] == name_1, f"Unexpected name: {rec_1}"
print(f"ORIGINAL_CONTAINER_ID={orig_cid}")
print(f"CREATED_RECORD_1 id={rec_1_id} name={rec_1['name']} servedBy={inst_1}")

# Stage 2: Scale out to 2 instances
print("\n[Stage 2] Scale out to 2 instances (scale=2)")
run_cmd(["docker", "compose", "up", "-d", "--scale", f"{SERVICE}=2", "--no-recreate"])
deadline = time.time() + WAIT_LIMIT_SEC
while time.time() < deadline:
    cids_2 = get_running_containers()
    if len(cids_2) == 2:
        break
    time.sleep(1)
else:
    raise RuntimeError(f"Expected 2 running containers, got {get_running_containers()}")

new_cid = next(c for c in cids_2 if c != orig_cid)
print(f"RUNNING_CONTAINERS={cids_2} (orig={orig_cid}, new={new_cid})")

seen_instances = {}
deadline = time.time() + WAIT_LIMIT_SEC
while time.time() < deadline and len(seen_instances) < 2:
    try:
        _, inst, got = http_json(base, f"/api/readers/{rec_1_id}", token=token)
        assert got["id"] == rec_1_id and got["name"] == name_1, f"Mismatch: {got}"
        seen_instances[inst] = seen_instances.get(inst, 0) + 1
    except Exception:
        pass
    time.sleep(0.5)

assert len(seen_instances) >= 2, f"Expected >=2 instances to serve requests, saw {seen_instances}"
print(f"DUAL_INSTANCE_QUERIES_OK recordId={rec_1_id} seenInstances={seen_instances}")
for cid in (orig_cid, new_cid):
    logs = run_cmd(["docker", "logs", "--tail", "30", cid], check=False)
    matched = [ln for ln in logs.splitlines() if f"Reader instance [{cid}] handling GET /api/readers/{rec_1_id}" in ln]
    if matched:
        print(f"LOG[{cid}] {matched[-1]}")

# Stage 3: Stop original container, verify read of record 1 + write/read of record 2
print(f"\n[Stage 3] Stop original container ({orig_cid}) and verify failover")
run_cmd(["docker", "stop", orig_cid])
_, inst_after_stop, got_1 = wait_for_request(
    base,
    f"/api/readers/{rec_1_id}",
    token=token,
    expect_instance_not=orig_cid,
    label="read record 1 after stopping original container",
)
assert got_1["id"] == rec_1_id and got_1["name"] == name_1, f"Record 1 mismatch: {got_1}"
print(f"READ_AFTER_STOP_OK id={got_1['id']} name={got_1['name']} servedBy={inst_after_stop}")

name_2 = f"停机扩容读者-{tag}"
_, inst_write_2, rec_2 = wait_for_request(
    base,
    "/api/readers",
    token=token,
    body={"name": name_2},
    expect_instance_not=orig_cid,
    label="create record 2 on remaining instance",
)
rec_2_id = rec_2["id"]
assert rec_2["name"] == name_2, f"Unexpected record 2: {rec_2}"
_, inst_read_2, got_2 = wait_for_request(
    base,
    f"/api/readers/{rec_2_id}",
    token=token,
    expect_instance_not=orig_cid,
    label="read back record 2",
)
assert got_2["id"] == rec_2_id and got_2["name"] == name_2, f"Record 2 readback mismatch: {got_2}"
print(f"WRITE_READ_AFTER_STOP_OK id={got_2['id']} name={got_2['name']} writeBy={inst_write_2} readBy={inst_read_2}")

# Stage 4: Restore original container, scale down to 1, verify both records persist
print("\n[Stage 4] Restore original container and scale down to 1 (scale=1)")
run_cmd(["docker", "start", orig_cid])
time.sleep(2)
run_cmd(["docker", "compose", "up", "-d", "--scale", f"{SERVICE}=1", "--no-recreate"])
deadline = time.time() + WAIT_LIMIT_SEC
while time.time() < deadline:
    cids_final = get_running_containers()
    if len(cids_final) == 1:
        break
    time.sleep(1)
else:
    raise RuntimeError(f"Expected 1 container after scale down, got {get_running_containers()}")

_, inst_final_1, final_1 = wait_for_request(
    base, f"/api/readers/{rec_1_id}", token=token, label="verify record 1 after scale down"
)
_, inst_final_2, final_2 = wait_for_request(
    base, f"/api/readers/{rec_2_id}", token=token, label="verify record 2 after scale down"
)
assert final_1["id"] == rec_1_id and final_1["name"] == name_1, f"Final record 1 mismatch: {final_1}"
assert final_2["id"] == rec_2_id and final_2["name"] == name_2, f"Final record 2 mismatch: {final_2}"
print(f"SCALE_DOWN_OK remainingContainer={cids_final[0]}")
print(f"FINAL_VERIFY_1 id={final_1['id']} name={final_1['name']} servedBy={inst_final_1}")
print(f"FINAL_VERIFY_2 id={final_2['id']} name={final_2['name']} servedBy={inst_final_2}")
print("\nALL SCALING CHECKS PASSED")
PYTHON
