"""Generate the shared MCP tool catalog from the existing relay. Run from any directory."""
import json
import sys
from pathlib import Path
root=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(root/'relay'))
from mcp_server import TOOLS
(root/'cloudflare/src/tools.json').write_text(json.dumps(TOOLS,indent=2)+'\n')
