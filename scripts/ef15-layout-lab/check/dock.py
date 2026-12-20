"""Run against the loopback LG-00 lab with Python Playwright and Chromium."""
from pathlib import Path
from playwright.sync_api import expect, sync_playwright

OUT = Path(__file__).resolve().parents[3] / "target" / "ef15-layout-lab"
URL = "http://127.0.0.1:18185/test/layout-lab"


def check(page):
    errors = []
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.goto(URL)
    if page.url.startswith("http://127.0.0.1:18185/login"):
        page.locator("input[name=username]").fill("admin")
        page.locator("input[name=password]").fill("admin")
        page.locator("input[name=password]").press("Enter")
        page.wait_for_url(lambda url: "/login" not in url)
        if not page.url.startswith(URL):
            page.goto(URL)

    dock = page.locator(".lg00-dock")
    main = dock.locator(".dock-main")
    top = dock.locator(".dock-top")
    bottom = dock.locator(".dock-bottom")

    def open_demo(name, snapshot=None):
        page.locator("#dock-" + name).click()
        dock.wait_for()
        expect(main).to_be_visible()
        page.locator("#dock-marks").click()
        expect(page.locator(".dock-marks")).to_be_visible()
        page.wait_for_timeout(450)
        print(name, [slot.evaluate("e => e.offsetHeight") for slot in (top, main, bottom)])
        page.screenshot(path=OUT / ("dock-" + (snapshot or name) + ".png"))
        assert dock.evaluate("e => e.scrollHeight <= e.clientHeight + 1")

    def close():
        page.locator("#dock-marks input").focus()
        page.keyboard.press("Escape")
        dock.wait_for(state="hidden", timeout=4000)

    def toggle(area, visible):
        page.locator("#dock-toggle-" + area).click()
        expect(dock.locator(".dock-" + area)).to_be_visible(visible=visible)

    open_demo("receipt")
    row = main.get_by_text("М-01 Втулка направляющая", exact=False).first
    row.click()
    clear = bottom.get_by_role("button", name="Снять выделение")
    expect(clear).to_be_enabled()
    height = main.bounding_box()["height"]
    # Drag the bottom edge of the live Vaadin window, keeping the same selection.
    edges = [edge.bounding_box() for edge in page.locator("vaadin-dialog .resizer").all()]
    edge = max((box for box in edges if box and box["width"] > 200), key=lambda box: box["y"])
    x, y = edge["x"] + edge["width"] / 2, edge["y"] + edge["height"] / 2
    for delta in (-90, 0):
        page.mouse.move(x, y if delta else y - 90)
        page.mouse.down()
        page.mouse.move(x, y + delta, steps=10)
        page.mouse.up()
        page.wait_for_timeout(350)
        resized = main.bounding_box()["height"]
        print("resize", resized)
        assert abs(resized - height - delta) < 3
        expect(clear).to_be_enabled()
    for area in ("top", "bottom", "main"):
        toggle(area, False)
        if area != "main":
            assert main.bounding_box()["height"] > height
        toggle(area, True)
        expect(clear).to_be_enabled()
        assert abs(main.bounding_box()["height"] - height) < 2
    clear.focus()
    page.keyboard.press("Space")
    expect(clear).to_be_disabled()
    close()

    open_demo("workshop")
    assert dock.bounding_box()["height"] < 230
    expect(bottom).to_be_hidden()
    close()

    open_demo("list")
    expect(main.locator("vaadin-split-layout").first).to_be_visible()
    main.get_by_text("Сборочный цех", exact=True).first.click()
    expect(main.get_by_text("Входящие накладные", exact=True).first).to_be_visible()
    page.screenshot(path=OUT / "dock-details.png")
    main.get_by_text("Поступление по номенклатуре", exact=True).first.click()
    summary = main.locator("#receipts-list")
    expect(summary.get_by_text("Втулка направляющая", exact=False).first).to_be_visible()
    expect(summary.get_by_text("84,0", exact=True)).to_be_visible()
    for caption in ("Обновить", "Ещё", "+ Условия", "Строк: 3"):
        expect(summary.get_by_text(caption, exact=True)).to_be_hidden()
    expect(summary.locator("vaadin-grid [part~='last-header-row']")).to_be_hidden()
    page.screenshot(path=OUT / "dock-receipts.png")
    main.get_by_text("Входящие накладные", exact=True).first.click()
    close()

    open_demo("selection")
    expect(top).to_be_hidden()
    assert abs(main.bounding_box()["y"] - dock.bounding_box()["y"]) < 2
    more = page.locator("vaadin-dialog .ipro-command-bar").get_by_text("Ещё", exact=True).first
    more.click()
    expect(page.get_by_text("Настройки", exact=True).first).to_be_visible()
    page.keyboard.press("Escape")
    main.get_by_text("Сборочный цех", exact=True).first.click()
    page.get_by_role("button", name="Выбрать", exact=True).click()
    dock.wait_for(state="hidden")
    expect(page.get_by_text("Выбран цех · Сборочный цех")).to_be_visible()

    page.locator("vaadin-select").nth(2).click()
    page.get_by_text("380 px", exact=True).last.click()
    page.get_by_text("Длинная шапка", exact=True).click()
    open_demo("receipt", "short")
    assert top.evaluate("e => e.scrollHeight > e.clientHeight")
    assert main.bounding_box()["height"] >= 100
    expect(bottom).to_be_in_viewport()
    close()
    assert not errors, errors


if __name__ == "__main__":
    with sync_playwright() as pw:
        browser = pw.chromium.launch()
        try:
            page = browser.new_page(viewport={"width": 1280, "height": 720})
            page.set_default_timeout(12000)
            check(page)
        except Exception:
            page.screenshot(path=OUT / "dock-failure.png")
            raise
        finally:
            browser.close()
