"""Run an Android release build with private resources outside the checkout."""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory


def copy_icon(directory, stock_icon, target):
    # Keep designer-provided density variants intact unless a master PNG is supplied.
    master = directory / ("notification.png" if target.name == "ic_stat_logo.png" else "icon.png")
    if not master.exists():
        shutil.copyfile(directory / "res" / target.parent.name / target.name, target)
        return

    from PIL import Image
    with Image.open(master) as source, Image.open(stock_icon) as template:
        if source.format != "PNG" or source.width != source.height:
            sys.exit(f"Expected a square PNG: {master}")
        source.convert("RGBA").resize(template.size, Image.Resampling.LANCZOS).save(target)


def main():
    if len(sys.argv) < 3:
        sys.exit("Usage: with-branding.py BRAND_DIR COMMAND [ARGS...]")
    directory = Path(sys.argv[1]).resolve()
    config = json.loads((directory / "brand.json").read_text(encoding="utf-8"))
    name = config["appName"]
    package = config["packageName"]
    stem = config["apkName"]
    if not re.fullmatch(r"[\w.-]+(?: [\w.-]+)*", name):
        sys.exit("Invalid appName")
    if not re.fullmatch(r"[a-zA-Z]\w*(?:\.[a-zA-Z]\w*)+", package, re.ASCII):
        sys.exit("Invalid packageName")
    if not re.fullmatch(r"[\w-][\w.-]*", stem):
        sys.exit("Invalid apkName")

    stock = Path(__file__).resolve().parent / "app/src/main/res"
    with TemporaryDirectory(prefix="android-brand-") as tmp:
        overlay = Path(tmp) / "res"
        for path in stock.glob("mipmap-*/ic_*.png"):
            target = overlay / path.relative_to(stock)
            target.parent.mkdir(exist_ok=True, parents=True)
            copy_icon(directory, path, target)
        (overlay / "values").mkdir(parents=True)
        background = directory / "res/values/ic_launcher_background.xml"
        if background.is_file():
            shutil.copyfile(background, overlay / "values" / background.name)
        strings = (stock / "values/strings.xml").read_text(encoding="utf-8")
        (overlay / "values/strings.xml").write_text(
            strings.replace("RustDesk", name), encoding="utf-8")
        env = dict(os.environ, RUD_ANDROID_APP_NAME=name, RUD_ANDROID_PACKAGE_NAME=package,
                   RUD_ANDROID_APK_NAME=stem, RUD_ANDROID_BRAND_RES=str(overlay))
        return subprocess.call(sys.argv[2:], env=env)


if __name__ == "__main__":
    sys.exit(main())
