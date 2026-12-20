"""Run against the local LG-00 process with Python Playwright and Chromium."""
from pathlib import Path
from playwright.sync_api import sync_playwright


def compare(page, output):
    url = "http://127.0.0.1:18185/test/layout-lab"
    page.goto(url)
    if page.url.startswith("http://127.0.0.1:18185/login"):
        page.locator("input[name=username]").fill("admin")
        page.locator("input[name=password]").fill("admin")
        page.locator("input[name=password]").press("Enter")
        page.wait_for_url(lambda target: "/login" not in target)
        if not page.url.startswith(url):
            page.goto(url)

    sizes = {}
    for look in "ABC":
        page.locator("#lg00-" + look).click()
        header = page.locator("vaadin-form-layout:visible")
        header.wait_for()
        page.locator("pre").first.filter(has_text="Окно браузера").wait_for()
        page.screenshot(path=output / f"receipt-{look}.png")
        if look == "A":
            assert page.locator(".lg00-card").count() == 0
        else:
            assert page.locator(f".lg00-card.lg00-{look}").is_visible(), look
        if look == "C":
            assert "12 / 12" in page.locator("pre").first.inner_text().splitlines()[1]
            tops = page.locator(".lg00-header [data-lg-field]").evaluate_all(
                "fields => fields.map(field => field.getBoundingClientRect().top)"
            )
            steps = [b - a for a, b in zip(tops, tops[1:])]
            assert len(steps) == 4 and max(steps) - min(steps) < 1, steps
        boxes = [header.bounding_box(), page.locator("vaadin-grid:visible").bounding_box()]
        sizes[look] = tuple(round(box[key]) for box in boxes for key in ("width", "height"))
        print(look, sizes[look])
        page.keyboard.press("Escape")
        header.wait_for(state="hidden")
    assert len(set(sizes.values())) == 3, sizes


if __name__ == "__main__":
    output = Path(__file__).resolve().parents[3] / "target" / "ef15-layout-lab"
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch()
        try:
            compare(browser.new_page(viewport={"width": 1280, "height": 720}), output)
        finally:
            browser.close()
