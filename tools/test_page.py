#!/usr/bin/env python3
"""End-to-end checks of the browser controller against the local mock server."""
import json
import os
import sys
import time
import urllib.request

from playwright.sync_api import sync_playwright

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
BUILD = os.path.join(ROOT, "build")
BASE = os.environ.get("TEST_BASE", "http://127.0.0.1:8765")
RESULT_FILE = os.environ.get("TEST_RESULT_FILE", "test_results.json")
SHOT_PREFIX = os.environ.get("TEST_SHOT_PREFIX", "shot")
CHROME = "/usr/local/bin/chromium"


def http_json(path, payload=None):
    data = None if payload is None else json.dumps(payload).encode("utf-8")
    req = urllib.request.Request(BASE + path, data=data, headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=5) as r:
        return json.loads(r.read().decode("utf-8"))


def requests_log():
    return http_json("/__requests", {})["requests"]


def main():
    os.makedirs(BUILD, exist_ok=True)
    results = {"ok": True, "checks": [], "errors": []}

    def check(name, cond, detail=""):
        results["checks"].append({"name": name, "pass": bool(cond), "detail": str(detail)})
        if not cond:
            results["ok"] = False

    http_json("/__reset", {})
    http_json("/__accessibility", {"enabled": True})
    skip_landscape = os.environ.get("TEST_SKIP_LANDSCAPE") == "1"
    if not skip_landscape:
        http_json("/__landscape", {"enabled": False})

    with sync_playwright() as p:
        browser = p.chromium.launch(executable_path=CHROME, headless=True,
                                    args=["--no-sandbox", "--disable-dev-shm-usage"])
        context = browser.new_context(viewport={"width": 1440, "height": 900}, device_scale_factor=1)
        page = context.new_page()
        console_errors = []
        page.on("console", lambda m: console_errors.append(m.text) if m.type == "error" else None)
        page.on("pageerror", lambda e: console_errors.append("pageerror: " + str(e)))

        page.goto(BASE + "/", wait_until="domcontentloaded")
        page.wait_for_selector(".stage.is-live", timeout=10000)
        page.wait_for_timeout(1200)
        page.screenshot(path=os.path.join(BUILD, SHOT_PREFIX + "_desktop_1440.png"))

        # Layout checks
        metrics = page.evaluate("""() => {
          const r = (sel) => { const e = document.querySelector(sel); const b = e.getBoundingClientRect(); return {x:b.x,y:b.y,w:b.width,h:b.height,right:b.right,bottom:b.bottom}; };
          return {
            vw: window.innerWidth, vh: window.innerHeight,
            img: r('#screen'), stage: r('#stage'), dock: r('.nav-dock'),
            left: r('.rail.left'), right: r('.rail.right'), topbar: r('.topbar'), hint: r('.hint-line'),
            scrollW: document.documentElement.scrollWidth, scrollH: document.documentElement.scrollHeight,
            pill: document.querySelector('#pillText').textContent,
            meta: document.querySelector('#metaChip').textContent,
            natural: [document.querySelector('#screen').naturalWidth, document.querySelector('#screen').naturalHeight],
            overflowStage: document.querySelector('#stage').scrollHeight > document.querySelector('#stage').clientHeight + 1
          };
        }""")
        results["metrics_1440"] = metrics
        check("stream live", page.locator(".stage.is-live").count() == 1)
        check("pill connected", metrics["pill"] == "已连接", metrics["pill"])
        check("meta shows dims/fps", "960×2112" in metrics["meta"] and "30 FPS" in metrics["meta"], metrics["meta"])
        check("img within viewport", metrics["img"]["y"] >= 0 and metrics["img"]["bottom"] <= metrics["vh"] and metrics["img"]["x"] >= 0 and metrics["img"]["right"] <= metrics["vw"], metrics["img"])
        check("no page scroll", metrics["scrollW"] <= metrics["vw"] and metrics["scrollH"] <= metrics["vh"] + 1, (metrics["scrollW"], metrics["scrollH"]))
        check("dock within viewport", metrics["dock"]["bottom"] <= metrics["vh"], metrics["dock"])
        check("stage aspect follows frame", abs(metrics["img"]["w"] / metrics["img"]["h"] - 960 / 2112) < 0.03, metrics["img"]["w"] / metrics["img"]["h"])
        check("img natural size matches default 960p", metrics["natural"] == [960, 2112], metrics["natural"])

        img = page.locator("#screen")
        box = img.bounding_box()
        cx, cy = box["x"] + box["width"] * 0.5, box["y"] + box["height"] * 0.5

        # Tap
        page.mouse.click(cx, cy)
        page.wait_for_timeout(700)
        log = requests_log()
        taps = [x for x in log if x.get("type") == "tap"]
        check("tap request sent", len(taps) == 1, taps)
        if taps:
            check("tap coords normalized", abs(taps[0]["nx"] - 0.5) < 0.03 and abs(taps[0]["ny"] - 0.5) < 0.03, taps[0])

        # Long press
        page.mouse.move(box["x"] + box["width"] * 0.25, box["y"] + box["height"] * 0.25)
        page.mouse.down()
        page.wait_for_timeout(700)
        page.mouse.up()
        page.wait_for_timeout(900)
        taps = [x for x in requests_log() if x.get("type") == "tap"]
        check("long press sent with ms=680", any(t.get("ms") == 680 for t in taps), taps)

        # Swipe
        sx, sy = box["x"] + box["width"] * 0.5, box["y"] + box["height"] * 0.72
        ex, ey = box["x"] + box["width"] * 0.5, box["y"] + box["height"] * 0.30
        page.mouse.move(sx, sy)
        page.mouse.down()
        for i in range(1, 9):
            page.mouse.move(sx + (ex - sx) * i / 8, sy + (ey - sy) * i / 8)
            page.wait_for_timeout(18)
        page.mouse.up()
        page.wait_for_timeout(1000)
        swipes = [x for x in requests_log() if x.get("type") == "swipe"]
        # v1.3.0 streams short swipe segments while dragging instead of
        # sending one swipe only after mouse up.
        check("drag streams swipe segments", len(swipes) >= 2, len(swipes))
        if swipes:
            first_s, last_s = swipes[0], swipes[-1]
            check("swipe path starts at pointer down",
                  abs(first_s["x1"] - 0.5) < 0.03 and abs(first_s["y1"] - 0.72) < 0.03, first_s)
            check("swipe path reaches release point",
                  abs(last_s["x2"] - 0.5) < 0.03 and abs(last_s["y2"] - 0.30) < 0.03, last_s)
            contiguous = all(
                abs(swipes[i]["x2"] - swipes[i + 1]["x1"]) < 0.01
                and abs(swipes[i]["y2"] - swipes[i + 1]["y1"]) < 0.01
                for i in range(len(swipes) - 1))
            check("swipe segments are contiguous", contiguous, swipes)
            check("swipe chunks are short for low latency",
                  all(24 <= s["ms"] <= 80 for s in swipes), [s["ms"] for s in swipes])

        # Keys
        for key in ["back", "home", "recents", "volume_up", "volume_down", "notifications", "quick_settings", "screenshot", "lock"]:
            page.locator(f'[data-key="{key}"]').first.click()
            page.wait_for_timeout(120)
        page.wait_for_timeout(600)
        keys = [x.get("action") for x in requests_log() if x.get("type") == "key"]
        check("all 9 shortcut keys sent", all(k in keys for k in ["back", "home", "recents", "volume_up", "volume_down", "notifications", "quick_settings", "screenshot", "lock"]), keys)

        # Right-click -> back
        before = len(keys)
        page.mouse.click(cx, cy, button="right")
        page.wait_for_timeout(500)
        keys2 = [x.get("action") for x in requests_log() if x.get("type") == "key"]
        check("right click sends back", len(keys2) == before + 1 and keys2[-1] == "back", keys2[-1])

        # Settings modal: resolution / fps / bitrate
        page.locator("#btnSettings").click()
        page.wait_for_timeout(300)
        check("settings modal opened", page.locator("#settingsModal.open").count() == 1)

        def settings_ui():
            return page.evaluate("""() => ({
              resVal: document.querySelector('#resolutionValue').textContent,
              fpsVal: document.querySelector('#fpsValue').textContent,
              bitVal: document.querySelector('#bitrateValue').textContent,
              hint: document.querySelector('#bitrateHint').textContent,
              summary: document.querySelector('#settingsSummary').innerText,
              range: document.querySelector('#bitrateRange').value,
              rangeDisabled: document.querySelector('#bitrateRange').disabled,
              meta: document.querySelector('#metaChip').textContent,
              resOn: document.querySelector('#resChips .chip.on') ? document.querySelector('#resChips .chip.on').getAttribute('data-res') : '',
              fpsOn: document.querySelector('#fpsChips .chip.on') ? document.querySelector('#fpsChips .chip.on').getAttribute('data-fps') : '',
              modeOn: document.querySelector('#bitrateModeGroup [data-bmode].on') ? document.querySelector('#bitrateModeGroup [data-bmode].on').getAttribute('data-bmode') : ''
            })""")

        s0 = settings_ui()
        results["settings_initial"] = s0
        check("settings initial chips", s0["resOn"] == "960" and s0["fpsOn"] == "30" and s0["modeOn"] == "auto", s0)
        check("settings initial values", "960p · 960×2112" in s0["resVal"] and s0["fpsVal"] == "30 FPS"
              and "自动 · 24.3 Mbps" in s0["bitVal"], s0)
        check("settings auto hint explains formula", "分辨率" in s0["hint"] and "帧率" in s0["hint"], s0["hint"])
        check("settings range disabled in auto", s0["rangeDisabled"] is True, s0["rangeDisabled"])
        check("settings live telemetry in summary", "960×2112" in s0["summary"] and "27.6 FPS" in s0["summary"]
              and "20.9 Mbps" in s0["summary"], s0["summary"])
        page.screenshot(path=os.path.join(BUILD, SHOT_PREFIX + "_settings_modal.png"))

        # Resolution: 1080p
        page.locator('#resChips [data-res="1080"]').click()
        page.wait_for_timeout(500)
        s1 = settings_ui()
        results["settings_1080"] = s1
        check("1080p applied with auto bitrate", "1080p · 1080×2376" in s1["resVal"]
              and "1080×2376" in s1["meta"] and "自动 · 30.8 Mbps" in s1["bitVal"], s1)
        cfg = [x for x in requests_log() if x.get("type") == "config"][-1]
        check("1080p config request sent", cfg.get("resolution") == "1080" and cfg.get("fps") == 30
              and cfg.get("bitrateMode") == "auto", cfg)
        try:
            page.wait_for_function("() => document.querySelector('#screen').naturalWidth === 1080", timeout=9000)
            nat1 = page.evaluate("() => [document.querySelector('#screen').naturalWidth, document.querySelector('#screen').naturalHeight]")
        except Exception:
            nat1 = page.evaluate("() => [document.querySelector('#screen').naturalWidth, document.querySelector('#screen').naturalHeight]")
        results["natural_1080"] = nat1
        check("stream frames switch to 1080p", nat1 == [1080, 2376], nat1)

        # FPS: 60
        page.locator('#fpsChips [data-fps="60"]').click()
        page.wait_for_timeout(500)
        s2 = settings_ui()
        results["settings_60fps"] = s2
        check("60 fps applied and auto bitrate recalculated", s2["fpsVal"] == "60 FPS" and "60 FPS" in s2["meta"]
              and "自动 · 61.6 Mbps" in s2["bitVal"], s2)
        cfg = [x for x in requests_log() if x.get("type") == "config"][-1]
        check("60 fps config request sent", cfg.get("fps") == 60 and cfg.get("resolution") == "1080", cfg)

        # Manual bitrate: toggle mode then drag slider
        page.locator('#bitrateModeGroup [data-bmode="manual"]').click()
        page.wait_for_timeout(500)
        s3 = settings_ui()
        results["settings_manual"] = s3
        check("manual mode uses stored 20 Mbps", s3["modeOn"] == "manual" and "手动 · 20.0 Mbps" in s3["bitVal"]
              and s3["rangeDisabled"] is False and abs(float(s3["range"]) - 20.0) < 0.01, s3)

        page.evaluate("""() => {
          const el = document.querySelector('#bitrateRange');
          el.value = '50';
          el.dispatchEvent(new Event('input', { bubbles: true }));
          el.dispatchEvent(new Event('change', { bubbles: true }));
        }""")
        page.wait_for_timeout(600)
        s4 = settings_ui()
        results["settings_manual_50"] = s4
        check("manual slider sets 50 Mbps", "手动 · 50.0 Mbps" in s4["bitVal"] and abs(float(s4["range"]) - 50.0) < 0.01, s4)
        cfg = [x for x in requests_log() if x.get("type") == "config"][-1]
        check("manual bitrate config request sent", cfg.get("bitrateMode") == "manual"
              and cfg.get("bitrateKbps") == 50000, cfg)
        page.screenshot(path=os.path.join(BUILD, SHOT_PREFIX + "_settings_manual.png"))

        # Back to auto -> recalculated 61.6 Mbps
        page.locator('#bitrateModeGroup [data-bmode="auto"]').click()
        page.wait_for_timeout(500)
        s5 = settings_ui()
        check("back to auto restores calculated bitrate", s5["modeOn"] == "auto" and "自动 · 61.6 Mbps" in s5["bitVal"]
              and s5["rangeDisabled"] is True, s5)

        # Reset to recommended defaults
        page.locator("#settingsReset").click()
        page.wait_for_timeout(600)
        s6 = settings_ui()
        results["settings_reset"] = s6
        check("reset restores 960p / 30 fps / auto", s6["resOn"] == "960" and s6["fpsOn"] == "30"
              and s6["modeOn"] == "auto" and "960p · 960×2112" in s6["resVal"]
              and s6["fpsVal"] == "30 FPS" and "自动 · 24.3 Mbps" in s6["bitVal"], s6)
        cfg = [x for x in requests_log() if x.get("type") == "config"][-1]
        check("reset config request sent", cfg.get("resolution") == "960" and cfg.get("fps") == 30
              and cfg.get("bitrateMode") == "auto" and cfg.get("bitrateKbps") == 20000, cfg)
        try:
            page.wait_for_function("() => document.querySelector('#screen').naturalWidth === 960", timeout=9000)
            nat2 = page.evaluate("() => [document.querySelector('#screen').naturalWidth, document.querySelector('#screen').naturalHeight]")
        except Exception:
            nat2 = page.evaluate("() => [document.querySelector('#screen').naturalWidth, document.querySelector('#screen').naturalHeight]")
        results["natural_960_after_reset"] = nat2
        check("stream frames back to 960p", nat2 == [960, 2112], nat2)

        # Server-side validation messages surfaced as JSON (mock mirrors CastService)
        bad = page.evaluate("""async () => {
          const post = async (body) => (await fetch('/api/config', {method:'POST', headers:{'Content-Type':'application/json'}, body: JSON.stringify(body)})).json();
          const a = await post({ resolution: '4k' });
          const b = await post({ fps: 61 });
          const c = await post({ fps: 3 });
          const d = await post({ bitrateMode: 'turbo' });
          const e = await post({ bitrateKbps: 500 });
          const f = await post({ bitrateKbps: 120000 });
          return [a.message, b.message, c.message, d.message, e.message, f.message];
        }""")
        results["config_validation"] = bad
        check("config validation messages", bad == ["不支持的分辨率选项", "帧率需在 5–60 FPS 之间", "帧率需在 5–60 FPS 之间",
              "码率模式不正确", "码率需在 2–100 Mbps 之间", "码率需在 2–100 Mbps 之间"], bad)

        # Close modal via button and via Escape
        page.locator("#settingsDone").click()
        page.wait_for_timeout(250)
        check("settings modal closed", page.locator("#settingsModal.open").count() == 0)
        page.locator("#btnSettings").click()
        page.wait_for_timeout(250)
        page.keyboard.press("Escape")
        page.wait_for_timeout(250)
        check("settings modal closes on Escape", page.locator("#settingsModal.open").count() == 0)

        # Text modal
        page.locator("#btnText").click()
        page.wait_for_timeout(250)
        check("text modal opened", page.locator("#textModal.open").count() == 1)
        page.locator("#textInput").fill("你好，手机")
        page.locator("#textSend").click()
        page.wait_for_timeout(700)
        check("text modal closed after send", page.locator("#textModal.open").count() == 0)
        texts = [x for x in requests_log() if x.get("type") == "text"]
        check("text request sent", len(texts) == 1 and texts[0].get("text") == "你好，手机", texts)

        # Accessibility off state
        http_json("/__accessibility", {"enabled": False})
        page.wait_for_timeout(1500)
        pill_cls = page.locator("#connPill").get_attribute("class")
        pill_txt = page.locator("#pillText").text_content()
        check("pill warns when accessibility off", "warn" in pill_cls and pill_txt == "已连接 · 仅画面", (pill_cls, pill_txt))
        page.screenshot(path=os.path.join(BUILD, SHOT_PREFIX + "_desktop_no_accessibility.png"))
        http_json("/__accessibility", {"enabled": True})
        page.wait_for_timeout(1400)

        check("no browser console errors", len(console_errors) == 0, console_errors)
        results["console_errors"] = console_errors
        context.close()

        # 1280x720 desktop check
        ctx2 = browser.new_context(viewport={"width": 1280, "height": 720}, device_scale_factor=1)
        p2 = ctx2.new_page()
        p2.goto(BASE + "/", wait_until="domcontentloaded")
        p2.wait_for_selector(".stage.is-live", timeout=10000)
        p2.wait_for_timeout(900)
        p2.screenshot(path=os.path.join(BUILD, SHOT_PREFIX + "_desktop_1280x720.png"))
        m2 = p2.evaluate("""() => {
          const r = (sel) => { const b = document.querySelector(sel).getBoundingClientRect(); return {x:b.x,y:b.y,w:b.width,h:b.height,right:b.right,bottom:b.bottom}; };
          return { vw: innerWidth, vh: innerHeight, img: r('#screen'), dock: r('.nav-dock'), hint: r('.hint-line'),
                   left: r('.rail.left'), right: r('.rail.right'), scrollH: document.documentElement.scrollHeight };
        }""")
        results["metrics_1280x720"] = m2
        check("1280x720 fits", m2["scrollH"] <= m2["vh"] + 1 and m2["dock"]["bottom"] <= m2["vh"] and m2["hint"]["bottom"] <= m2["dock"]["y"] + 2 and m2["img"]["y"] >= 50, m2)
        ctx2.close()

        # Mobile-ish browser check
        ctx3 = browser.new_context(viewport={"width": 430, "height": 900}, device_scale_factor=1)
        p3 = ctx3.new_page()
        p3.goto(BASE + "/", wait_until="domcontentloaded")
        p3.wait_for_selector(".stage.is-live", timeout=10000)
        p3.wait_for_timeout(900)
        p3.screenshot(path=os.path.join(BUILD, SHOT_PREFIX + "_mobile_430.png"), full_page=True)
        m3 = p3.evaluate("""() => ({ vw: innerWidth, scrollW: document.documentElement.scrollWidth, imgW: document.querySelector('#screen').getBoundingClientRect().width })""")
        results["metrics_430"] = m3
        check("mobile no horizontal overflow", m3["scrollW"] <= m3["vw"] + 1, m3)
        ctx3.close()

        # Landscape phone frame (rotation) check
        if not skip_landscape:
            http_json("/__landscape", {"enabled": True})
            ctx4 = browser.new_context(viewport={"width": 1440, "height": 900}, device_scale_factor=1)
            p4 = ctx4.new_page()
            p4.goto(BASE + "/", wait_until="domcontentloaded")
            p4.wait_for_selector(".stage.is-live", timeout=10000)
            try:
                p4.wait_for_function("() => document.querySelector('#metaChip').textContent.indexOf('2112×960') >= 0", timeout=8000)
            except Exception:
                pass
            p4.wait_for_timeout(1000)
            p4.screenshot(path=os.path.join(BUILD, SHOT_PREFIX + "_landscape_1440.png"))
            m4 = p4.evaluate("""() => {
              const r = (sel) => { const b = document.querySelector(sel).getBoundingClientRect(); return {x:b.x,y:b.y,w:b.width,h:b.height,right:b.right,bottom:b.bottom}; };
              return { vw: innerWidth, vh: innerHeight, img: r('#screen'), hint: r('.hint-line'), dock: r('.nav-dock'),
                       scrollW: document.documentElement.scrollWidth, scrollH: document.documentElement.scrollHeight,
                       meta: document.querySelector('#metaChip').textContent };
            }""")
            results["metrics_landscape_1440"] = m4
            check("landscape meta follows frame", "2112×960" in m4["meta"] and "30 FPS" in m4["meta"], m4["meta"])
            check("landscape aspect follows frame", abs(m4["img"]["w"] / m4["img"]["h"] - 2112 / 960) < 0.04, m4["img"]["w"] / m4["img"]["h"])
            check("landscape fits viewport", m4["img"]["y"] >= 0 and m4["img"]["bottom"] <= m4["vh"]
                  and m4["hint"]["bottom"] <= m4["dock"]["y"] + 2 and m4["scrollW"] <= m4["vw"]
                  and m4["scrollH"] <= m4["vh"] + 1, m4)
            ctx4.close()
            http_json("/__landscape", {"enabled": False})
        browser.close()

    with open(os.path.join(BUILD, RESULT_FILE), "w", encoding="utf-8") as f:
        json.dump(results, f, ensure_ascii=False, indent=2)

    passed = sum(1 for c in results["checks"] if c["pass"])
    total = len(results["checks"])
    print(f"PASSED {passed}/{total}")
    for c in results["checks"]:
        mark = "PASS" if c["pass"] else "FAIL"
        print(f"[{mark}] {c['name']}" + (f" :: {c['detail']}" if (not c["pass"]) else ""))
    print("OK" if results["ok"] else "FAILED")
    sys.exit(0 if results["ok"] else 1)


if __name__ == "__main__":
    main()