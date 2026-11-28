#!/usr/bin/env python3
"""
QR 코드로 안드로이드 휴대폰 화면 미러링

동작 방식
  1. PC에 페어링용 QR 코드를 띄운다 (Android 무선 디버깅 형식: WIFI:T:ADB;S:<이름>;P:<비밀번호>;;)
  2. 휴대폰: 개발자 옵션 > 무선 디버깅 > "QR 코드로 기기 페어링" 으로 스캔
  3. 휴대폰이 mDNS(_adb-tls-pairing._tcp)로 광고하면 PC가 찾아서 `adb pair` 실행
  4. 연결용 서비스(_adb-tls-connect._tcp)를 찾아 `adb connect` 실행
  5. scrcpy 로 화면 미러링 시작

필요한 것: Python 3.8+, adb(platform-tools), scrcpy, `pip install -r requirements.txt`
PC와 휴대폰은 같은 Wi-Fi에 있어야 합니다.
"""
from __future__ import annotations

import argparse
import queue
import secrets
import shutil
import string
import subprocess
import sys
import threading
import time

try:
    import qrcode
    from zeroconf import IPVersion, ServiceBrowser, ServiceStateChange, Zeroconf
except ImportError:
    sys.exit("필요한 패키지가 없습니다. 먼저 실행하세요:  pip install -r requirements.txt")

PAIR_TYPE = "_adb-tls-pairing._tcp.local."
CONNECT_TYPE = "_adb-tls-connect._tcp.local."


# ---------------------------------------------------------------- 유틸
def rand_str(n: int, alphabet: str) -> str:
    return "".join(secrets.choice(alphabet) for _ in range(n))


def run(cmd: list[str], timeout: float = 30) -> str:
    p = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    return (p.stdout + p.stderr).strip()


class ServiceFinder:
    """mDNS 서비스를 찾아 조건(match)에 맞는 첫 번째 (ip, port)를 돌려준다."""

    def __init__(self, zc: Zeroconf, service_type: str, match):
        self._match = match
        self._found = threading.Event()
        self.result: tuple[str, int, str] | None = None
        self._browser = ServiceBrowser(zc, service_type, handlers=[self._on_change])

    def _on_change(self, zeroconf, service_type, name, state_change):
        if state_change not in (ServiceStateChange.Added, ServiceStateChange.Updated):
            return
        if self._found.is_set():
            return
        info = zeroconf.get_service_info(service_type, name, timeout=3000)
        if not info or not info.port:
            return
        addrs = info.parsed_addresses(IPVersion.V4Only) or info.parsed_addresses()
        for ip in addrs:
            if self._match(name, ip):
                self.result = (ip, info.port, name)
                self._found.set()
                return

    def wait(self, timeout: float | None) -> tuple[str, int, str] | None:
        self._found.wait(timeout)
        self._browser.cancel()
        return self.result


# ---------------------------------------------------------------- 페어링/연결 작업
class Worker(threading.Thread):
    def __init__(self, svc_name: str, password: str, timeout: float):
        super().__init__(daemon=True)
        self.svc_name = svc_name
        self.password = password
        self.timeout = timeout
        self.status: "queue.Queue[str]" = queue.Queue()
        self.serial: str | None = None
        self.error: str | None = None
        self.done = threading.Event()

    def say(self, msg: str):
        print(msg, flush=True)
        self.status.put(msg)

    def run(self):
        zc = Zeroconf(ip_version=IPVersion.V4Only)
        try:
            self._run(zc)
        except Exception as e:  # noqa: BLE001
            self.error = f"오류: {e}"
            self.say(self.error)
        finally:
            zc.close()
            self.done.set()

    def _run(self, zc: Zeroconf):
        # 연결 서비스는 페어링 직후 나타나므로 미리 브라우징을 시작해 둔다
        pair_ip: dict[str, str] = {}
        connect_finder = ServiceFinder(
            zc, CONNECT_TYPE, lambda name, ip: pair_ip.get("ip") == ip
        )

        self.say("휴대폰에서 QR 코드를 스캔하길 기다리는 중...")
        pair = ServiceFinder(
            zc, PAIR_TYPE, lambda name, ip: name.startswith(self.svc_name + ".")
        ).wait(self.timeout)
        if not pair:
            self.error = "시간 초과: 휴대폰을 찾지 못했습니다. 같은 Wi-Fi인지 확인하세요."
            self.say(self.error)
            return

        ip, port, _ = pair
        pair_ip["ip"] = ip
        self.say(f"휴대폰 발견: {ip}:{port}  → 페어링 중...")
        out = run(["adb", "pair", f"{ip}:{port}", self.password])
        if "Successfully paired" not in out:
            self.error = f"페어링 실패: {out}"
            self.say(self.error)
            return
        self.say("페어링 성공! 연결 포트를 찾는 중...")

        conn = connect_finder.wait(30)
        if not conn:
            # 이미 브라우저가 놓쳤을 수 있으니 adb 의 mDNS 결과로 한 번 더 시도
            conn = self._from_adb_mdns(ip)
        if not conn:
            self.error = "연결 포트를 찾지 못했습니다. 무선 디버깅 화면의 'IP 주소 및 포트'로 `adb connect` 해 보세요."
            self.say(self.error)
            return

        serial = f"{conn[0]}:{conn[1]}"
        self.say(f"{serial} 에 연결 중...")
        for _ in range(5):
            out = run(["adb", "connect", serial])
            if "connected to" in out:
                break
            time.sleep(1)
        else:
            self.error = f"연결 실패: {out}"
            self.say(self.error)
            return

        self.serial = serial
        self.say("연결 완료! 미러링을 시작합니다.")

    @staticmethod
    def _from_adb_mdns(ip: str):
        out = run(["adb", "mdns", "services"])
        for line in out.splitlines():
            if CONNECT_TYPE.rstrip(".").replace(".local", "") in line and ip in line:
                host = line.split()[-1]
                h, _, p = host.rpartition(":")
                if p.isdigit():
                    return (h, int(p), line)
        return None


# ---------------------------------------------------------------- QR 표시
def show_terminal_qr(qr):
    print()
    qr.print_ascii(invert=True)
    print()


def show_gui_qr(qr, worker: Worker, payload: str) -> bool:
    """tkinter 창에 QR을 띄운다. tkinter 가 없거나 화면이 없으면 False."""
    try:
        import tkinter as tk
        root = tk.Tk()
    except Exception:  # noqa: BLE001
        return False

    root.title("QR 화면 미러링")
    root.configure(bg="white")
    matrix = qr.get_matrix()
    cell = max(4, 360 // len(matrix))
    size = cell * len(matrix)

    tk.Label(root, text="휴대폰으로 스캔하세요", font=("", 16, "bold"), bg="white").pack(pady=(16, 4))
    tk.Label(
        root,
        text="설정 > 개발자 옵션 > 무선 디버깅 > QR 코드로 기기 페어링",
        bg="white", fg="#555",
    ).pack()
    canvas = tk.Canvas(root, width=size, height=size, bg="white", highlightthickness=0)
    canvas.pack(padx=24, pady=12)
    for y, row in enumerate(matrix):
        for x, on in enumerate(row):
            if on:
                canvas.create_rectangle(
                    x * cell, y * cell, (x + 1) * cell, (y + 1) * cell, fill="black", width=0
                )
    status = tk.StringVar(value="대기 중...")
    tk.Label(root, textvariable=status, bg="white", wraplength=size, fg="#1a5").pack(pady=(0, 16))

    def poll():
        try:
            while True:
                status.set(worker.status.get_nowait())
        except queue.Empty:
            pass
        if worker.done.is_set():
            root.after(1200 if worker.serial else 5000, root.destroy)
            return
        root.after(200, poll)

    root.protocol("WM_DELETE_WINDOW", lambda: (root.destroy(), sys.exit(0)))
    worker.start()
    poll()
    root.mainloop()
    return True


# ---------------------------------------------------------------- main
def main():
    ap = argparse.ArgumentParser(
        description="QR 코드로 안드로이드 화면 미러링 (ADB 무선 디버깅 + scrcpy)",
        epilog="scrcpy 옵션은 -- 뒤에 붙이세요. 예: python qr_mirror.py -- --max-size 1024 --turn-screen-off",
    )
    ap.add_argument("--no-gui", action="store_true", help="창 대신 터미널에 QR 출력")
    ap.add_argument("--timeout", type=float, default=180, help="스캔 대기 시간(초), 기본 180")
    ap.add_argument("--no-scrcpy", action="store_true", help="연결만 하고 scrcpy 는 실행하지 않음")
    ap.add_argument("scrcpy_args", nargs=argparse.REMAINDER, help=argparse.SUPPRESS)
    args = ap.parse_args()
    extra = [a for a in args.scrcpy_args if a != "--"]

    for tool in ["adb"] + ([] if args.no_scrcpy else ["scrcpy"]):
        if not shutil.which(tool):
            sys.exit(f"'{tool}' 을(를) 찾을 수 없습니다. 설치 후 PATH에 추가하세요. (README 참고)")

    run(["adb", "start-server"])

    svc_name = "ADB_WIFI_" + rand_str(6, string.ascii_uppercase + string.digits)
    password = rand_str(10, string.ascii_letters + string.digits)
    payload = f"WIFI:T:ADB;S:{svc_name};P:{password};;"

    qr = qrcode.QRCode(border=2, error_correction=qrcode.constants.ERROR_CORRECT_M)
    qr.add_data(payload)
    qr.make(fit=True)

    worker = Worker(svc_name, password, args.timeout)

    print("=" * 60)
    print(" 휴대폰: 설정 > 개발자 옵션 > 무선 디버깅 > 'QR 코드로 기기 페어링'")
    print(" PC와 휴대폰이 같은 Wi-Fi에 있어야 합니다.")
    print("=" * 60)

    if args.no_gui or not show_gui_qr(qr, worker, payload):
        show_terminal_qr(qr)
        worker.start()
        try:
            worker.done.wait()
        except KeyboardInterrupt:
            sys.exit("\n취소했습니다.")
    worker.done.wait()

    if not worker.serial:
        sys.exit(1)
    if args.no_scrcpy:
        print(f"연결됨: {worker.serial}  (scrcpy -s {worker.serial} 로 미러링 가능)")
        return
    sys.exit(subprocess.call(["scrcpy", "-s", worker.serial, *extra]))


if __name__ == "__main__":
    main()
