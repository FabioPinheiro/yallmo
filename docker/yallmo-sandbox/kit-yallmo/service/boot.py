#!/usr/bin/python3 -I
"""Root SBX lifecycle hook. Application control uses native systemctl --user."""
from pathlib import Path
import sys

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
from yallmo_service.runtime import boot

if __name__ == "__main__":
    sys.exit(boot())
