"""Run from the repository root against the isolated LG-05 lab (test H2)."""
from pathlib import Path
import json
from playwright.sync_api import sync_playwright

out = Path("target/lg05")
out.mkdir(parents=True, exist_ok=True)
url = "http://127.0.0.1:18185/test/lg05"
pw = sync_playwright().start()
browser = pw.chromium.launch(ignore_default_args=["--hide-scrollbars"])
page = browser.new_page(viewport={"width": 1280, "height": 720}, locale="ru-RU")
page.set_default_timeout(10000)
page.goto(url)
if "/login" in page.url:
    page.locator("input[name=username]").fill("admin")
    page.locator("input[name=password]").fill("admin")
    page.locator("input[name=password]").press("Enter")
    page.wait_for_url(lambda target: "/login" not in target)
    if not page.url.startswith(url):
        page.goto(url)

split = page.locator("#host vaadin-split-layout")
handle = split.locator('[part="splitter"]')
draft = page.locator("#draft input").first
split.wait_for()
page.wait_for_timeout(700)
results = {}


def click(title):
    page.get_by_text(title, exact=True).first.click()
    page.wait_for_timeout(350)


def width(px):
    page.locator("#host").evaluate("(e,w)=>e.style.width=w+'px'", px)
    page.wait_for_timeout(230)


def height(px):
    page.locator(".ipro-split").evaluate("(e,h)=>e.style.height=h+'px'", px)
    page.wait_for_timeout(230)


def read(name, shot=False):
    data = split.evaluate("""s => {
        const rect = e => {
            const r = e.getBoundingClientRect();
            return [r.x, r.y, r.width, r.height];
        };
        const delta = e => [e.scrollWidth-e.clientWidth, e.scrollHeight-e.clientHeight];
        return {panes:[delta(s.firstElementChild), delta(s.lastElementChild)], box:rect(s), a:rect(s.firstElementChild), b:rect(s.lastElementChild),
            handle:rect(s.shadowRoot.querySelector('[part=splitter]')),
            grids:[...s.querySelectorAll('vaadin-grid')].map(rect),
            overflow:[s.scrollWidth-s.clientWidth,s.scrollHeight-s.clientHeight],
            doc:document.documentElement.scrollWidth-innerWidth};
    }""")
    results[name] = data
    print(name, json.dumps(data), flush=True)
    (out / "measurements.json").write_text(json.dumps(results, indent=2), encoding="utf-8")
    if shot:
        page.screenshot(path=out / (name + ".png"), full_page=True)
    return data


def drag(dx, dy=0):
    r = handle.bounding_box()
    x, y = r["x"] + r["width"]/2, r["y"] + r["height"]/2
    page.mouse.move(x, y)
    page.mouse.down()
    page.mouse.move(x + dx, y + dy, steps=20)
    page.mouse.up()
    page.wait_for_timeout(500)


def pair(data, expected=None, axis=2):
    a, b = data["a"][axis], data["b"][axis]
    assert data["handle"][axis] > 0
    assert abs(a + b + data["handle"][axis] - data["box"][axis]) <= 1
    assert min(a, b) >= (180 if axis == 2 else 120) - 0.1
    if expected is not None:
        assert abs(a - (a+b)*expected) <= 1, (a, b, expected)
    return a/(a+b)


def stacked(data):
    assert data["handle"][2:] == [0, 0]
    assert data["b"][1] >= data["a"][1] + data["a"][3] - 1
    assert min(data["a"][2], data["b"][2]) >= data["box"][2]-16
    assert not data["doc"] and not data["overflow"][0]


def single(data, key):
    other = "a" if key == "b" else "b"
    assert data["handle"][2:] == data[other][2:] == [0, 0]
    assert data[key][2:] == data["box"][2:]


def scroll_grids():
    grids = split.locator("vaadin-grid")
    def offsets():
        return grids.evaluate_all("gs=>gs.map(g=>g.shadowRoot.querySelector('#table').scrollTop)")
    assert offsets() == [0, 0]
    for index in (0, 1):
        before = offsets()
        box = grids.nth(index).bounding_box()
        page.mouse.move(box["x"]+50, box["y"]+box["height"]-26)
        page.mouse.wheel(0, 200)
        page.wait_for_timeout(350)
        after = offsets()
        assert after[index] > before[index] and after[1-index] == before[1-index]
    print("Independent scroll", offsets(), flush=True)


def resize_and_drag():
    pair(read("start", True), .35)
    page.get_by_text("Фланец 2", exact=True).first.click()
    click("Факт")
    click("Только сборка")
    draft.fill("Проверить допуск втулки")
    drag(120)
    saved = pair(read("drag", True))
    assert abs(saved-.35) > .10
    draft.focus()
    ref = draft.element_handle()
    for w in [800, 650, 649, 430, 800, 960]:
        width(w)
        m = read("width-"+str(w)+("-back" if w == 800 and "width-800" in results else ""), w in (430, 650, 960))
        if w < 650:
            stacked(m)
        else:
            pair(m, saved)
        assert ref.evaluate("e=>e.isConnected && e.matches(':focus')")
        assert draft.input_value() == "Проверить допуск втулки"
        assert page.get_by_text("Только сборка", exact=True).is_visible()
        assert page.locator("vaadin-tabsheet vaadin-checkbox").first.evaluate("e=>e.checked")
        assert page.locator("vaadin-grid").last.evaluate("g=>g.size") == 20
        assert page.locator("vaadin-grid").first.evaluate("g=>g.selectedItems.length") == 1

    click("Вторая")
    single(read("first", True), "a")
    click("Первая")
    assert not split.is_visible()
    click("Вторая")
    single(read("second", True), "b")
    click("Первая")
    pair(read("both", True), saved)
    assert draft.input_value() == "Проверить допуск втулки"
    click("Переподключить")
    split.wait_for()
    pair(read("attached"), saved)
    click("Рядом")
    pair(read("new"), .35)
    assert draft.input_value() == ""
    scroll_grids()
    click("Первая")
    click("Вторая")
    click("Рядом")
    assert not split.is_visible()
    click("Первая")
    single(read("hidden-start"), "a")
    click("Вторая")
    pair(read("revealed"), .35)


def limits():
    for label, key in [("10%", "a"), ("90%", "b")]:
        click(label)
        assert abs(read("initial-"+key)[key][2] - 180) <= 1
    click("Рядом")
    for dx, key in [(-480, "a"), (1000, "b")]:
        drag(dx)
        m = read("edge-"+key)
        ratio = pair(m)
        assert abs(m[key][2] - 180) <= 1
        width(1180)
        pair(read("grow-"+key), ratio)
        width(960)

    click("Детали")
    width(368)
    pair(read("detail368"), .5)
    width(367)
    stacked(read("detail367", True))
    width(960)
    pair(read("detail960"), .5)

    click("Друг под другом")
    pair(read("vertical", True), .55, 3)
    scroll_grids()
    drag(0, -85)
    ratio = pair(read("vertical-drag", True), axis=3)
    assert abs(ratio-.55) > .1
    click("Первая")
    single(read("bottom"), "b")
    click("Первая")
    pair(read("vertical-back"), ratio, 3)
    height(248)
    pair(read("height248"), .5, 3)
    height(247)
    stacked(read("height247", True))
    assert min(g[3] for g in results["height247"]["grids"]) >= 100
    height(190)
    small = read("height190")
    stacked(small)
    assert small["overflow"][1] > 0
    split.evaluate("s=>s.scrollTop=s.scrollHeight")
    bottom = read("low-bottom", True)
    assert bottom["b"][1] + bottom["b"][3] <= bottom["box"][1] + 191
    assert min(g[3] for g in bottom["grids"]) >= 100
    height(480)
    pair(read("height480"), ratio, 3)
    for dy, key in [(-420, "a"), (560, "b")]:
        drag(0, dy)
        m = read("vertical-edge-"+key)
        pair(m, axis=3)
        assert abs(m[key][3] - 120) <= 1


def auto_and_compact():
    click("Автовысота")
    m = read("auto", True)
    pair(m, .5)
    assert min(r[3] for r in m["grids"]) >= 219
    width(430)
    n = read("auto430", True)
    stacked(n)
    assert n["box"][3] > m["box"][3] * 1.7
    width(960)
    pair(read("auto960"), .5)
    click("Компактно")
    page.set_viewport_size({"width":1920, "height":1080})
    click("Рядом")
    width(1250)
    pair(read("compact", True), .35)
    drag(100)
    ratio = pair(read("compact-drag"))
    width(500)
    stacked(read("compact500"))
    width(1250)
    pair(read("compact-back"), ratio)
    click("Компактно")


try:
    resize_and_drag()
    limits()
    auto_and_compact()
    print("PASS", len(results))
except Exception:
    page.screenshot(path=out / "failure.png", full_page=True)
    raise
finally:
    browser.close()
    pw.stop()
