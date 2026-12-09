import asyncio, hashlib, ipaddress, json, os, queue, secrets, socket, ssl, tempfile, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import tkinter as tk
from tkinter import messagebox
from PIL import Image, ImageTk, ImageOps
import qrcode
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID
from websockets.asyncio.server import serve

PORT = 8765

def lan_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("192.0.2.1", 9))
        candidate = s.getsockname()[0]
        if ipaddress.ip_address(candidate).is_private:
            return candidate
    except OSError:
        pass
    finally:
        s.close()
    for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
        candidate = info[4][0]
        if ipaddress.ip_address(candidate).is_private and not candidate.startswith("127."):
            return candidate
    raise RuntimeError("Не найден IPv4-адрес Wi-Fi/LAN")

def make_tls_files(folder):
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "PhoneLink local pairing")])
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key())
        .serial_number(x509.random_serial_number()).not_valid_before(__import__('datetime').datetime.now(__import__('datetime').timezone.utc) - __import__('datetime').timedelta(minutes=1))
        .not_valid_after(__import__('datetime').datetime.now(__import__('datetime').timezone.utc) + __import__('datetime').timedelta(days=2))
        .add_extension(x509.SubjectAlternativeName([x509.DNSName("localhost")]), critical=False)
        .sign(key, hashes.SHA256()))
    cert_bytes = cert.public_bytes(serialization.Encoding.DER)
    fingerprint = hashlib.sha256(cert_bytes).hexdigest()
    cert_path, key_path = os.path.join(folder, "cert.pem"), os.path.join(folder, "key.pem")
    open(cert_path, "wb").write(cert.public_bytes(serialization.Encoding.PEM))
    open(key_path, "wb").write(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.TraditionalOpenSSL, serialization.NoEncryption()))
    return cert_path, key_path, fingerprint

class PhoneLink:
    def __init__(self, root):
        self.root = root
        self.loop = None
        self.stop_event = None
        self.server = None
        self.connection = None
        self.token = None
        self.expiry = 0
        self.temp = None
        self.frame_queue = queue.Queue(maxsize=1)
        self.latest = None
        self.qr_photo = None
        self.frame_photo = None
        self.bounds = None
        self.api_token = secrets.token_urlsafe(32)
        self.api_dir = os.path.join(os.environ.get("LOCALAPPDATA", os.path.expanduser("~")), "PhoneLink")
        os.makedirs(self.api_dir, exist_ok=True)
        self.api_session_path = os.path.join(self.api_dir, "session.json")
        controller = self
        class ApiHandler(BaseHTTPRequestHandler):
            def log_message(self, *_args):
                pass
            def _authorized(self):
                supplied = self.headers.get("Authorization", "")
                return secrets.compare_digest(supplied, "Bearer " + controller.api_token)
            def _json(self, code, payload):
                body = json.dumps(payload).encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers(); self.wfile.write(body)
            def do_GET(self):
                if self.path != "/status": return self._json(404, {"error":"not_found"})
                if not self._authorized(): return self._json(401, {"error":"unauthorized"})
                self._json(200, {"connected": controller.connection is not None, "server_running": bool(controller.loop and controller.loop.is_running()), "frame_available": controller.latest is not None})
            def do_POST(self):
                if not self._authorized(): return self._json(401, {"error":"unauthorized"})
                if self.path == "/stop":
                    controller.root.after(0, controller.stop)
                    return self._json(200, {"ok":True,"message":"stop_requested"})
                if self.path != "/tap": return self._json(404, {"error":"not_found"})
                try:
                    size = int(self.headers.get("Content-Length", "0"))
                    if not 0 < size <= 1024: raise ValueError("bad_length")
                    payload = json.loads(self.rfile.read(size).decode("utf-8"))
                    x, y = int(payload["x"]), int(payload["y"])
                    if not controller.send_frame_tap(x, y): return self._json(409, {"error":"not_connected_or_out_of_bounds"})
                    return self._json(200, {"ok":True,"x":x,"y":y})
                except Exception:
                    return self._json(400, {"error":"invalid_request"})
        self.api_httpd = ThreadingHTTPServer(("127.0.0.1", 0), ApiHandler)
        self.api_port = self.api_httpd.server_address[1]
        with open(self.api_session_path, "w", encoding="utf-8") as session_file:
            json.dump({"host":"127.0.0.1", "port":self.api_port, "token":self.api_token}, session_file)
        threading.Thread(target=self.api_httpd.serve_forever, daemon=True).start()
        root.title("PhoneLink — управление телефоном в локальной сети")
        root.geometry("860x700")
        root.minsize(720, 600)
        tk.Label(root, text="PhoneLink", font=("Segoe UI", 22, "bold")).pack(pady=(12, 2))
        tk.Label(root, text="Локальное подключение • QR-код одноразовый • экран транслируется только после подтверждения Android", wraplength=800).pack(pady=(0, 10))
        controls = tk.Frame(root); controls.pack(fill="x", padx=16)
        self.start_btn = tk.Button(controls, text="Запустить сервер и показать QR", command=self.start, height=2)
        self.start_btn.pack(side="left", padx=4)
        self.refresh_btn = tk.Button(controls, text="Обновить QR", command=self.refresh_qr, state="disabled")
        self.refresh_btn.pack(side="left", padx=4)
        self.stop_btn = tk.Button(controls, text="Остановить", command=self.stop, state="disabled")
        self.stop_btn.pack(side="left", padx=4)
        self.status = tk.StringVar(value="Не подключено")
        tk.Label(root, textvariable=self.status, font=("Segoe UI", 11, "bold")).pack(pady=8)
        body = tk.Frame(root); body.pack(fill="both", expand=True, padx=16, pady=8)
        left = tk.Frame(body); left.pack(side="left", fill="y", padx=(0, 16))
        self.qr_label = tk.Label(left, text="Здесь появится QR-код", width=40, height=18, relief="groove")
        self.qr_label.pack()
        self.address = tk.StringVar(value="")
        tk.Label(left, textvariable=self.address, justify="left", wraplength=300).pack(pady=8)
        tk.Label(left, text="Сканируйте код только на своём ПК и телефоне.", wraplength=300, fg="#8b3a3a").pack()
        right = tk.Frame(body); right.pack(side="left", fill="both", expand=True)
        tk.Label(right, text="Экран телефона · нажмите по изображению для касания").pack()
        self.canvas = tk.Canvas(right, bg="#17191d", highlightthickness=0, width=420, height=560)
        self.canvas.pack(fill="both", expand=True, pady=4)
        self.canvas.bind("<Button-1>", self.tap)
        tk.Label(root, text=f"Локальный API для Desktop Commander: 127.0.0.1:{self.api_port} · CLI: desktop\\phone_link_cli.py", fg="#666").pack(pady=(0, 4))
        tk.Label(root, text="Сеанс локальный. Остановите его кнопкой сверху или системным уведомлением Android.", fg="#666").pack(pady=(0, 10))
        self.root.after(120, self.poll_frames)
        self.root.protocol("WM_DELETE_WINDOW", self.close)

    def start(self):
        if self.loop and self.loop.is_running(): return
        self.start_btn.config(state="disabled")
        self.status.set("Запускаю локальный защищённый сервер…")
        threading.Thread(target=self.server_thread, daemon=True).start()

    def server_thread(self):
        self.loop = asyncio.new_event_loop(); asyncio.set_event_loop(self.loop)
        self.temp = tempfile.TemporaryDirectory(prefix="phonelink-")
        try:
            cert, key, self.fingerprint = make_tls_files(self.temp.name)
            self.context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            self.context.minimum_version = ssl.TLSVersion.TLSv1_2
            self.context.load_cert_chain(cert, key)
            self.host = lan_ip()
            self.loop.run_until_complete(self.run_server())
        except Exception as exc:
            message = str(exc)
            self.root.after(0, lambda m=message: self.server_error(m))
        finally:
            if self.temp: self.temp.cleanup(); self.temp = None
            self.root.after(0, self.server_stopped)

    async def run_server(self):
        self.stop_event = asyncio.Event()
        async with serve(self.handle_client, "0.0.0.0", PORT, ssl=self.context, max_size=12 * 1024 * 1024, ping_interval=20, ping_timeout=20):
            self.root.after(0, self.server_ready)
            await self.stop_event.wait()

    def make_qr(self):
        self.token = secrets.token_urlsafe(32)
        self.expiry = time.time() + 120
        data = {"app":"PhoneLink","version":1,"host":self.host,"port":PORT,"token":self.token,"fingerprint":self.fingerprint}
        img = qrcode.make(json.dumps(data, separators=(",", ":"))).convert("RGB")
        img = img.resize((280, 280), Image.Resampling.NEAREST)
        self.qr_photo = ImageTk.PhotoImage(img)
        self.qr_label.config(image=self.qr_photo, text="")
        self.address.set(f"wss://{self.host}:{PORT}\nQR действует 2 минуты или до первого подключения.\nОтпечаток TLS: {self.fingerprint[:20]}…")

    def server_ready(self):
        self.start_btn.config(state="disabled"); self.refresh_btn.config(state="normal"); self.stop_btn.config(state="normal")
        self.make_qr(); self.status.set("Ожидаю сканирование QR на телефоне")

    async def handle_client(self, ws):
        if self.connection is not None:
            await ws.close(4001, "A phone is already paired"); return
        try:
            raw = await asyncio.wait_for(ws.recv(), timeout=20)
            if not isinstance(raw, str): await ws.close(4002, "Pairing required"); return
            msg = json.loads(raw)
            if msg.get("type") != "pair" or not self.token or time.time() > self.expiry or not secrets.compare_digest(str(msg.get("token", "")), self.token):
                await ws.close(4003, "Invalid or expired pairing QR"); return
            self.token = None
            self.connection = ws
            await ws.send(json.dumps({"type":"paired","message":"Connected"}))
            self.root.after(0, lambda: self.status.set("Телефон подключён • ожидание видеокадров"))
            async for data in ws:
                if isinstance(data, bytes):
                    try:
                        image = Image.open(__import__('io').BytesIO(data)).convert("RGB")
                        try: self.frame_queue.get_nowait()
                        except queue.Empty: pass
                        self.frame_queue.put_nowait(image)
                    except Exception: pass
                else:
                    try:
                        event = json.loads(data)
                        if event.get("type") == "error":
                            self.root.after(0, lambda t=event.get("message", "Ошибка телефона"): self.status.set(t))
                    except Exception: pass
        except Exception:
            pass
        finally:
            if self.connection is ws: self.connection = None
            self.root.after(0, lambda: self.status.set("Телефон отключён • можно обновить QR"))

    def refresh_qr(self):
        if self.loop and self.loop.is_running() and self.connection is None:
            self.root.after(0, self.make_qr)

    def send_frame_tap(self, x, y):
        if not self.connection or not self.latest or not self.loop: return False
        if x < 0 or y < 0 or x >= self.latest.width or y >= self.latest.height: return False
        payload = json.dumps({"type":"tap","x":int(x),"y":int(y)})
        future = asyncio.run_coroutine_threadsafe(self.connection.send(payload), self.loop)
        try:
            future.result(timeout=1)
            return True
        except Exception:
            return False

    def tap(self, event):
        if not self.connection or not self.latest or not self.bounds: return
        x0, y0, w, h = self.bounds
        if not (x0 <= event.x <= x0+w and y0 <= event.y <= y0+h): return
        x = int((event.x - x0) * self.latest.width / w)
        y = int((event.y - y0) * self.latest.height / h)
        self.send_frame_tap(x, y)

    def poll_frames(self):
        try:
            while True: self.latest = self.frame_queue.get_nowait()
        except queue.Empty: pass
        if self.latest:
            cw, ch = max(1, self.canvas.winfo_width()), max(1, self.canvas.winfo_height())
            disp = ImageOps.contain(self.latest, (cw, ch))
            self.frame_photo = ImageTk.PhotoImage(disp)
            x, y = (cw-disp.width)//2, (ch-disp.height)//2
            self.bounds = (x, y, disp.width, disp.height)
            self.canvas.delete("all"); self.canvas.create_image(x, y, image=self.frame_photo, anchor="nw")
        self.root.after(120, self.poll_frames)

    def stop(self):
        if self.loop and self.loop.is_running() and self.stop_event:
            self.root.after(0, lambda: self.status.set("Останавливаю сервер…"))
            self.loop.call_soon_threadsafe(self.stop_event.set)

    def server_error(self, message):
        self.status.set("Ошибка: " + message)
        messagebox.showerror("PhoneLink", message)

    def server_stopped(self):
        self.start_btn.config(state="normal"); self.refresh_btn.config(state="disabled"); self.stop_btn.config(state="disabled")
        self.qr_label.config(image="", text="Здесь появится QR-код")
        self.address.set(""); self.status.set("Сервер остановлен")
        self.connection = None; self.latest = None; self.bounds = None

    def close(self):
        self.stop()
        try: self.api_httpd.shutdown(); self.api_httpd.server_close()
        except Exception: pass
        try: os.remove(self.api_session_path)
        except OSError: pass
        self.root.after(300, self.root.destroy)

if __name__ == "__main__":
    root = tk.Tk()
    app = PhoneLink(root)
    root.mainloop()
