"""Exercise grouped EF1 fields and actual Vaadin splitters on the local lab."""
from pathlib import Path
from playwright.sync_api import expect, sync_playwright

OUT = Path(__file__).resolve().parents[3] / "target" / "ef15-layout-lab"
URL = "http://127.0.0.1:18185/test/layout-lab"


def check(page):
    errors = []
    page.on("pageerror", lambda e: errors.append(str(e)))
    page.goto(URL)
    if page.url.startswith("http://127.0.0.1:18185/login"):
        page.locator("input[name=username]").fill("admin")
        page.locator("input[name=password]").fill("admin")
        page.locator("input[name=password]").press("Enter")
        page.wait_for_url(lambda url: "/login" not in url)
        if not page.url.startswith(URL):
            page.goto(URL)

    def resize(width):
        page.set_viewport_size({"width": width, "height": 720})
        page.wait_for_timeout(550)

    def drag(handle, dx, dy):
        box = handle.bounding_box()
        x, y = box["x"] + box["width"]/2, box["y"] + box["height"]/2
        page.mouse.move(x, y)
        page.mouse.down()
        page.mouse.move(x + dx, y + dy, steps=14)
        page.mouse.up()
        page.wait_for_timeout(350)

    for name in ("row", "groups", "side", "stack"):
        page.locator("#dock-" + name).click()
        header = page.locator(".lab-groups")
        expect(header).to_be_visible(timeout=12000)
        page.wait_for_timeout(600)
        page.screenshot(path=OUT / ("lab-" + name + ".png"))
        groups = header.locator(".lab-horizontal > .lab-vertical")
        assert groups.count() == 2
        assert abs(groups.first.bounding_box()["y"] - groups.last.bounding_box()["y"]) < 2
        expect(header.locator("[data-lg-field]")).to_have_count(5)
        if name == "row":
            number = header.locator('[data-lg-field="number"]')
            date = header.locator('[data-lg-field="date"]')
            n = number.bounding_box()
            d = date.bounding_box()
            assert abs(n["y"] - d["y"]) < 2
            assert 12 <= groups.last.bounding_box()["x"] - n["x"] - n["width"] <= 20
            journal = header.locator('[data-lg-field="journal"]').bounding_box()
            assert abs(d["x"] + d["width"] - journal["x"] - journal["width"]) < 2
        print(name, "wide", header.bounding_box()["height"])
        if name in ("side", "stack"):
            panes = page.locator(".lab-pane")
            handle = page.locator(".lab-split [part=splitter]")
            side = name == "side"
            axis = "width" if side else "height"
            expect(panes.last.get_by_role("button", name="Добавить").first).to_be_enabled()
            panes.last.get_by_text("ОП-01 Сборка", exact=False).first.click()
            edit = panes.last.get_by_role("button", name="Изменить").first
            expect(edit).to_be_enabled()
            initial = panes.first.bounding_box()[axis]
            drag(handle, 72 if side else 0, 0 if side else 30)
            moved = panes.first.bounding_box()[axis]
            print(name, "drag", initial, moved)
            assert moved > initial + 15
            toggles = page.locator(".lab-sides vaadin-checkbox")
            for i in [0, 1]:
                toggles.nth(i).click()
                expect(panes.nth(i)).to_be_hidden()
                expect(handle).to_be_hidden()
                assert panes.nth(1-i).bounding_box()[axis] > initial * 1.8
                toggles.nth(i).click()
                expect(handle).to_be_visible()
                expect(edit).to_be_enabled()
                assert abs(panes.first.bounding_box()[axis] - moved) < 3
            comment = header.locator('[data-lg-field="comment"] input').first
            original = comment.input_value()
            comment.fill("Проверка черновика")
            expect(comment).to_be_focused()
        resize(565)
        page.screenshot(path=OUT / ("lab-" + name + "-narrow.png"))
        print(name, "narrow", header.bounding_box()["height"])
        assert groups.first.bounding_box()["y"] < groups.last.bounding_box()["y"]
        if name == "row":
            assert abs(number.bounding_box()["x"] - date.bounding_box()["x"]) < 2
        assert header.evaluate("e => e.scrollWidth <= e.clientWidth+1")
        if name == "side":
            expect(handle).to_be_hidden()
            assert panes.first.bounding_box()["y"] < panes.last.bounding_box()["y"]
        resize(1280)
        if name in ("side", "stack"):
            expect(comment).to_have_value("Проверка черновика")
            expect(comment).to_be_focused()
            expect(edit).to_be_enabled()
            assert abs(panes.first.bounding_box()[axis] - moved) < 3
            comment.fill(original)
            drag(handle, -365 if side else 0, 0 if side else -160)
            minimum = panes.first.bounding_box()[axis]
            print(name, "minimum", minimum)
            assert abs(minimum - (180 if side else 120)) < 2
            page.get_by_role("button", name="Поровну").click()
            page.wait_for_timeout(400)
            assert abs(panes.first.bounding_box()[axis] - initial) < 3
        # A new page discards this isolated test UI without saving edits.
        page.goto(URL)
    assert not errors, errors


if __name__ == "__main__":
    with sync_playwright() as pw:
        browser = pw.chromium.launch()
        page = browser.new_page(viewport={"width": 1280, "height": 720})
        page.set_default_timeout(12000)
        try:
            check(page)
        except Exception:
            page.screenshot(path=OUT / "lab-error.png")
            raise
        finally:
            browser.close()
