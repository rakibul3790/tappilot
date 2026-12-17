"""Owner commands, run on the VPS:

  python cli.py phone-code     one-time setup code for pairing the phone (10 min)
  python cli.py status         paired phone and connected AIs
  python cli.py revoke AI_ID   remove an AI's access
"""
import datetime
import os
import sys

from config import Settings, load_dotenv
from store import Store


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
    print(__doc__)
    return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
