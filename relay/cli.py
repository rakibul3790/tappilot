"""Owner commands, run on the VPS:

  python cli.py phone-code     one-time setup code for pairing the phone (10 min)
  python cli.py status         paired phone and connected AIs
  python cli.py revoke AI_ID   remove an AI's access
  python cli.py add-client CLIENT_ID REDIRECT_URI [NAME]
                               allow an AI app that comes with a fixed client_id
                               (no dynamic registration). REDIRECT_URI must be https
                               and is matched exactly. Sign-in still needs the phone
                               code and Allow on the phone.
  python cli.py clients        list the fixed clients added with add-client
  python cli.py remove-client CLIENT_ID
  python cli.py timing [HOURS] speed per tool (median / p95 ms), last 24 h by default
"""
import datetime
import os
import sys

from config import Settings, load_dotenv
from oauth import static_client_ok
from store import Store
import timings


def main(argv):
    load_dotenv(os.environ.get("TAPPILOT_ENV_FILE", os.path.join(os.path.dirname(os.path.abspath(__file__)), ".env")))
    settings = Settings()
    store = Store(settings.db_path)
    cmd = argv[1] if len(argv) > 1 else "help"
    if cmd == "phone-code":
        code, ttl = store.new_code("phone")
        print(f"Relay address : {settings.public_url}")
        print(f"Setup code    : {code[:3]} {code[3:]}")
        print(f"Valid for {ttl // 60} minutes, one time only.")
        return 0
    if cmd == "status":
        dev = store.device()
        print("Phone:", "paired" if dev else "not paired")
        for ai in store.list_ais():
            used = datetime.datetime.fromtimestamp(ai["last_used"]).isoformat(" ", "minutes") if ai["last_used"] else "never"
            print(f"  {ai['id']}  {ai['name']}  ({ai['kind']}, last used {used})")
        return 0
    if cmd == "revoke" and len(argv) > 2:
        print("Removed." if store.revoke_ai(argv[2]) else "No such active AI.")
        return 0
    if cmd == "add-client" and len(argv) > 3:
        client_id, uri = argv[2], argv[3]
        name = " ".join(argv[4:]).strip() or "AI app"
        if not static_client_ok(client_id, [uri]):
            print("Not added: CLIENT_ID must be letters/digits/._~- and REDIRECT_URI a plain https address.")
            return 1
        old = store.client(client_id)
        if old and old["kind"] != "static":
            print("Not added: that client_id is already used by another app.")
            return 1
        uris = sorted(set((old["redirect_uris"] if old else []) + [uri]))
        store.save_client(client_id, name, uris, "static")
        print(f"Added {name} ({client_id}). Allowed return address(es):")
        for u in uris:
            print("  " + u)
        return 0
    if cmd == "clients":
        rows = store.list_clients("static")
        if not rows:
            print("No fixed clients.")
        for r in rows:
            print(f"  {r['client_id']}  {r['name']}  {' '.join(r['redirect_uris'])}")
        return 0
    if cmd == "remove-client" and len(argv) > 2:
        print("Removed." if store.remove_client(argv[2], "static") else "No such fixed client.")
        return 0
    if cmd == "timing":
        hours = float(argv[2]) if len(argv) > 2 else 24
        rows = timings.summary(settings.data_dir, since_s=hours * 3600)
        if not rows:
            print("No timing data yet.")
            return 0
        print(f"Last {hours:g} h. ms = milliseconds. total = whole call, phone = time on the phone.")
        print(f"{'tool':<16}{'calls':>6}{'ok':>5}{'total med':>11}{'total p95':>11}{'phone med':>11}{'phone p95':>11}")
        for tool, r in rows.items():
            f = lambda v: "-" if v is None else str(v)
            print(f"{tool:<16}{r['n']:>6}{r['ok']:>5}{f(r['median']):>11}{f(r['p95']):>11}{f(r['phone_median']):>11}{f(r['phone_p95']):>11}")
        return 0
    print(__doc__)
    return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
