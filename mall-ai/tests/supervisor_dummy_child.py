# -*- coding: utf-8 -*-
"""监督者测试用的 dummy 子进程：按 `--lifetime` 秒自行退出（0 = 长睡等被杀）。

只做「活/死」两种状态，不连任何外部服务；退出码由 `--exit-code` 控制，
供监督者的退出记账断言用。
"""

import argparse
import time

if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--lifetime", type=float, default=0.0)
    ap.add_argument("--exit-code", type=int, default=0)
    args = ap.parse_args()
    if args.lifetime <= 0:
        time.sleep(3600)
    else:
        time.sleep(args.lifetime)
    raise SystemExit(args.exit_code)
