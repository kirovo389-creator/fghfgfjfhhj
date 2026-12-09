import argparse, json, os, sys, urllib.error, urllib.request

SESSION = os.path.join(os.environ.get("LOCALAPPDATA", os.path.expanduser("~")), "PhoneLink", "session.json")

def call(path, payload=None):
    try:
        with open(SESSION, encoding="utf-8") as f: session = json.load(f)
        data = None if payload is None else json.dumps(payload).encode("utf-8")
        req = urllib.request.Request(
            f"http://{session['host']}:{session['port']}{path}", data=data,
            headers={"Authorization": "Bearer " + session["token"], "Content-Type": "application/json"},
            method="GET" if data is None else "POST")
        with urllib.request.urlopen(req, timeout=3) as response:
            result = json.loads(response.read().decode("utf-8"))
        print(json.dumps(result, ensure_ascii=False))
        return 0
    except (OSError, KeyError, ValueError, urllib.error.URLError) as exc:
        print(json.dumps({"ok":False,"error":str(exc)}, ensure_ascii=False))
        return 1

parser = argparse.ArgumentParser(description="PhoneLink local control bridge")
sub = parser.add_subparsers(dest="command", required=True)
sub.add_parser("status")
tap = sub.add_parser("tap", help="Send a tap using screenshot pixel coordinates")
tap.add_argument("x", type=int); tap.add_argument("y", type=int)
sub.add_parser("stop")
args = parser.parse_args()
if args.command == "status": sys.exit(call("/status"))
elif args.command == "tap": sys.exit(call("/tap", {"x":args.x,"y":args.y}))
else: sys.exit(call("/stop", {}))
