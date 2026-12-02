#!/usr/bin/env python3
"""Exercise an OS 6 headset. Requires Python 3.9+, adb and PICO CLI for spatial captures."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
from xml.etree import ElementTree

PACKAGE = "com.pinchdrop.spatial"
ACTIVITY = PACKAGE + "/.MainActivity"
SCENES = {
    "00-autumn": ("北京 · 银杏", "Beijing · Ginkgo"),
    "02-waterfall": ("塞里雅兰瀑布", "Seljalandsfoss"),
    "10-snow": ("伊尔库茨克 · 粉色雪夜", "Irkutsk · Pink Snow at Night"),
    "11-lake": ("伊尔库茨克 · 湖畔", "Irkutsk · Snow by the Lake"),
}
ROOT = Path(__file__).resolve().parents[1]
ADB = os.environ.get("ADB", "adb")
last_power_check = 0.0
sleep_events = 0
empty_captures = 0
running_rehearsal = False

class DeviceSuspended(RuntimeError):
    pass

class IncompleteTiming(RuntimeError):
    pass

def adb(*args, timeout=30):
    result = subprocess.run([ADB, *args], text=True, capture_output=True, timeout=timeout)
    if result.returncode:
        raise RuntimeError(f"adb {args} exited {result.returncode}: {result.stderr.strip()}")
    return result.stdout.strip()

def start(*args):
    adb("shell", "am", "force-stop", PACKAGE)
    adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
    response = adb("shell", "am", "start", "-W", "-n", ACTIVITY, *args)
    if "Status: ok" not in response:
        raise RuntimeError(response)
    return wait(lambda: adb("shell", "pidof", "-s", PACKAGE), "app process")

def wait(operation, reason, seconds=35):
    until = time.monotonic() + seconds
    while time.monotonic() < until:
        value = operation()
        if value:
            return value
        wake_if_asleep()
        time.sleep(.35)
    raise RuntimeError("Timeout waiting for " + reason)

def wake_if_asleep():
    global last_power_check, sleep_events
    now = time.monotonic()
    if now - last_power_check < 2:
        return
    last_power_check = now
    state = adb("shell", "dumpsys", "power")
    if not re.search(r"\bmWakefulness=(Asleep|Dozing)\b", state):
        return
    sleep_events += 1
    print("DEVICE_SUSPENDED: waking headset; the system paused the app", flush=True)
    adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
    if running_rehearsal:
        raise DeviceSuspended("Interrupted gesture must restart with fresh input")

def logs(pid):
    return adb("logcat", "-d", "--pid=" + pid, "-v", "brief", "-s",
               "PinchDropStage", "PinchDropRender", "AndroidRuntime")

def log_update(pid, marker, previous_count=0):
    def poll():
        current = logs(pid)
        if "FATAL EXCEPTION" in current:
            raise RuntimeError(current[-3000:])
        return current if current.count(marker) > previous_count else None
    return wait(poll, marker)

def replay(scene, mode, evidence, run):
    pid = start("--es", "debugMode", mode, "--es", "sceneId", scene)
    try:
        log = log_update(pid, "PICKUP_STATUS REVEALED")
        required = ["SCENE_READY " + scene]
        if mode == "phone":
            required += ["MANUAL_ALIGNMENT_CORNER BOTTOM_LEFT", "MANUAL_ALIGNMENT_CORNER BOTTOM_RIGHT",
                         "MANUAL_ALIGNMENT_CORNER TOP_RIGHT",
                         "MANUAL_ALIGNMENT complete"]
        required += ["PICKUP_STATUS OPEN_HAND", "PICKUP_STATUS READY", "PICKUP_STATUS COLLECTING",
                     "PICKUP_STATUS OPEN_TO_REVEAL", "PICKUP_STATUS REVEALING", "PICKUP_STATUS REVEALED"]
        pos = -1
        for marker in required:
            pos = log.find(marker, pos + 1)
            if pos < 0:
                raise RuntimeError(f"{mode} {scene}: missing or unordered {marker}")
        for marker in ["SPARK_MESH_UPDATED", "SCENE_TARGETS_VISIBLE", "GAUSSIAN_REVEAL_SHOW"]:
            if marker not in log:
                raise RuntimeError(f"{mode} {scene}: missing {marker}")
        assert_alive(pid)
        for phase in ("COLLECTING", "REVEALING"):
            if not re.search(rf"APP_FRAME_INTERVAL scene={re.escape(scene)} phase={phase} samples=\d+ .*p95Ms=", log):
                raise IncompleteTiming(f"{mode} {scene}: missing {phase} callback timings")
        match = re.search(r"SCENE_READY \S+ loadMs=(\d+)", log)
        if not match:
            raise RuntimeError("Scene loading timer missing")
        return {"scene": scene, "input": mode, "round": run, "loadMs": int(match.group(1))}
    finally:
        if evidence:
            (evidence / f"round-{run}-{scene}-{mode}.log").write_text(logs(pid))

def assert_alive(pid):
    if adb("shell", "pidof", "-s", PACKAGE) != pid:
        raise RuntimeError("App restarted unexpectedly")

def resource_labels(variants=("values", "values-zh-rCN")):
    labels = {}
    for variant in variants:
        document = ElementTree.parse(ROOT / "app/src/main/res" / variant / "strings.xml")
        for item in document.findall("string"):
            labels.setdefault(item.get("name"), set()).add("".join(item.itertext()))
    return labels

def window_nodes():
    tree = json.loads(adb("shell", "uiautomator", "spatial", "snapshot", "--package", PACKAGE,
                          "--max-nodes", "160"))
    return {n["id"]: n for n in tree.get("nodes", [])}

def button(labels):
    nodes = window_nodes()
    for node in nodes.values():
        if not ({node.get("text"), node.get("contentDescription")} & set(labels)):
            continue
        while node and not node["clickable"]:
            node = nodes.get(node["parentNodeId"])
        if node and node["enabled"] and node["visibleToUser"]:
            return node["id"]
    return None

def click(labels):
    def perform():
        node = button(labels)
        if not node:
            return False
        answer = json.loads(adb("shell", "uiautomator", "spatial", "action", "--package", PACKAGE,
                                "--node-id", node, "--action-id", "16"))
        if answer.get("error", {}).get("code") == "STALE_NODE":
            return False  # Window was resized/recomposed after the snapshot.
        if not answer.get("ok") or answer.get("performed") is not True:
            raise RuntimeError(str(answer))
        return True
    wait(perform, f"click on {labels}")

def check_placement_axis(pid, labels, caption, increase, decrease, upper_bound, step, marker, field):
    def current_value():
        for node in window_nodes().values():
            for template in labels[caption]:
                pattern = re.escape(template).replace(r"%1\$d", r"(-?\d+)").replace(r"%1\$\+d", r"([+-]?\d+)")
                found = re.fullmatch(pattern, node.get("text") or "")
                if found:
                    return found.group(1)
        return None
    initial = int(wait(current_value, caption))
    delta = -step if initial + step > upper_bound else step
    forward, reverse = (decrease, increase) if delta < 0 else (increase, decrease)
    for key, expected in [(forward, initial + delta), (reverse, initial)]:
        previous = logs(pid).count(marker)
        click(labels[key])
        change = log_update(pid, marker, previous).rsplit(marker, 1)[-1].splitlines()[0]
        if not re.search(rf"\b{field}={expected}\b", change):
            raise RuntimeError(f"Expected {field}={expected}, got {change}")

def capture_scene(pid, labels, path):
    global empty_captures
    command = ["pico-cli", "capture", "screenshot", "--spatial", "--size", "1280x720",
               "--out", str(path.resolve()), "--replace"]
    if os.environ.get("ANDROID_SERIAL"):
        command += ["--device", os.environ["ANDROID_SERIAL"]]
    for attempt in range(3):
        wait(lambda: button(labels["show_controls"]), "visible minimized scene controls")
        subprocess.run(command, check=True, timeout=20)
        with path.open("rb") as image:
            if image.read(8) == b"\x89PNG\r\n\x1a\n" and path.stat().st_size >= 10_000:
                return
        empty_captures += 1
        rejected = path.parent / "empty-captures"
        rejected.mkdir(exist_ok=True)
        path.rename(rejected / f"{path.stem}-{attempt + 1}.png")
        print(f"EMPTY_CAPTURE: {path.stem}; checking the same process and scene again", flush=True)
        assert_alive(pid)
        wake_if_asleep()
        adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
        time.sleep(1)
    raise RuntimeError(f"No valid spatial capture after three attempts for {path.stem}")

def experience(evidence, locale):
    labels = resource_labels(("values-zh-rCN",) if locale == "zh-CN" else ("values",)) if locale else resource_labels()
    # A distribution APK must ignore rehearsal and scene override extras.
    pid = start("--es", "debugMode", "pickup", "--es", "sceneId", "11-lake")
    first = log_update(pid, "SCENE_READY ")
    active = re.findall(r"SCENE_READY (\S+)", first)[-1]
    if "DEBUG_PICKUP" in first or active != next(iter(SCENES)):
        raise RuntimeError("Distribution APK accepted a debug override")
    results = []
    try:
        for scene, titles in SCENES.items():
            if active != scene:
                choose(pid, labels, scene, titles)
            active = scene
            for trial in range(2):
                existing = logs(pid)
                before = existing.count("PICKUP_STATUS REVEALED")
                click(labels["preview_mode"])
                log_update(pid, "PICKUP_STATUS REVEALED", before)
                log = log_update(pid, "SCENE_VIEW_IDLE", existing.count("SCENE_VIEW_IDLE"))
                for marker in ["GAUSSIAN_REVEAL_SHOW", "SCENE_TARGETS_VISIBLE"]:
                    if log.count(marker) <= existing.count(marker):
                        raise RuntimeError(f"No fresh {marker} for {scene}")
                if evidence and trial == 0:
                    if scene == "00-autumn":
                        click(labels["show_controls"])
                        click(labels["placement"])
                        check_placement_axis(pid, labels, "scene_distance", "move_scene_farther", "move_scene_nearer",
                                             336, 10, "SCENE_VIEW_DISTANCE", "distanceCm")
                        check_placement_axis(pid, labels, "scene_height", "move_scene_higher", "move_scene_lower",
                                             300, 15, "SCENE_VIEW_HEIGHT", "heightCm")
                        click(labels["placement_back"])
                    hidden_before = log.count("CONTROLS_WINDOW_HIDE")
                    click(labels["hide_panel"])
                    log_update(pid, "CONTROLS_WINDOW_HIDE", hidden_before)
                    wait(lambda: button(labels["show_controls"]), "in-stage reopen control")
                    time.sleep(.4)
                    capture_scene(pid, labels, evidence / f"{scene}.png")
                    reopen_before = log.count("CONTROLS_WINDOW_REOPEN")
                    click(labels["show_controls"])
                    reopened = log_update(pid, "CONTROLS_WINDOW_REOPEN", reopen_before)
                    if reopened.count("SCENE_LOAD_START") != log.count("SCENE_LOAD_START"):
                        raise RuntimeError("Hiding the control window reloaded the scene")
                click(labels["reset"])
                if not button(labels["preview_mode"]):
                    click(labels["show_controls"])
            assert_alive(pid)
            usage = adb("shell", "dumpsys", "meminfo", "-s", pid)
            resident = re.search(r"TOTAL PSS:\s*(\d+)\s*TOTAL RSS:\s*(\d+)", usage)
            row = {"scene": scene, "uiPreviews": 2}
            if resident:
                row.update(pssKiB=int(resident.group(1)), rssKiB=int(resident.group(2)))
            results.append(row)
            if evidence:
                (evidence / "experience-progress.json").write_text(json.dumps(results, indent=2))
            print("PASS normal controls", scene, flush=True)
        choose(pid, labels, "00-autumn", SCENES["00-autumn"])
        if "DEBUG_PICKUP" in logs(pid):
            raise RuntimeError("Debug replay appeared in the experience build")
        return results
    finally:
        if evidence:
            (evidence / "experience.log").write_text(logs(pid))

def choose(pid, labels, scene, titles):
    previous = logs(pid).count("SCENE_READY " + scene)
    click(labels["choose_scene"])
    click(titles)
    log_update(pid, "SCENE_READY " + scene, previous)

def main():
    global running_rehearsal
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=["rehearsal", "experience"])
    parser.add_argument("--apk", type=Path, help="Install the specified APK before running")
    parser.add_argument("--rounds", type=int, default=3, help="Independent cold runs per scene for rehearsal")
    parser.add_argument("--evidence", type=Path, help="Save per-run logs, summary and normal-mode captures")
    parser.add_argument("--locale", choices=["en-US", "zh-CN"], help="Test only this app in the selected language, then restore it")
    args = parser.parse_args()
    if not 1 <= args.rounds <= 20:
        parser.error("--rounds must be within 1–20")
    if args.evidence:
        args.evidence.mkdir(exist_ok=True, parents=True)
    if args.apk:
        output = adb("install", "-r", str(args.apk), timeout=120)
        if "Success" not in output:
            raise RuntimeError(output)
    results = []
    original_locale = None
    try:
        if args.locale:
            language = adb("shell", "cmd", "locale", "get-app-locales", PACKAGE)
            saved = re.search(r"\[([^\]]*)\]", language)
            if saved is None:
                raise RuntimeError("Could not determine the current app locale: " + language)
            original_locale = saved.group(1)
            adb("shell", "cmd", "locale", "set-app-locales", PACKAGE, "--locales", args.locale)
        if args.mode == "experience":
            results = experience(args.evidence, args.locale)
        else:
            for run in range(1, args.rounds + 1):
                for i, scene in enumerate(SCENES):
                    mode = "phone" if (i + run) % 2 else "pickup"
                    interruptions = {"sleep": 0, "timing": 0}
                    for retry in range(3):
                        running_rehearsal = True
                        try:
                            row = replay(scene, mode, args.evidence, run)
                            row.update(sleepRestarts=interruptions["sleep"], timingRestarts=interruptions["timing"])
                            break
                        except (DeviceSuspended, IncompleteTiming) as error:
                            kind = "sleep" if isinstance(error, DeviceSuspended) else "timing"
                            interruptions[kind] += 1
                            print(f"Repeating {scene} cold run: {error}", flush=True)
                            if args.evidence:
                                path = args.evidence / f"round-{run}-{scene}-{mode}.log"
                                if path.exists():
                                    path.rename(path.with_suffix(f".{kind}-{retry + 1}.log"))
                            if retry == 2:
                                raise
                        finally:
                            running_rehearsal = False
                    results.append(row)
                    print("PASS", row, flush=True)
    finally:
        if args.evidence:
            (args.evidence / "summary.json").write_text(json.dumps(results, indent=2))
            (args.evidence / "headset.json").write_text(json.dumps({"observedAutoSleeps": sleep_events,
                                                                    "emptyCaptures": empty_captures, "appLocale": args.locale}))
        if original_locale is not None:
            restore = ["--locales", original_locale] if original_locale else []
            adb("shell", "cmd", "locale", "set-app-locales", PACKAGE, *restore)
        start()

if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, subprocess.SubprocessError) as exc:
        sys.exit(str(exc))
