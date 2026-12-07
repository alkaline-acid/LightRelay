from base64 import b64decode
from functools import partial
from hashlib import sha256
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
import os
from pathlib import Path
from threading import Thread

from playwright.sync_api import sync_playwright


class Handler(SimpleHTTPRequestHandler):
    def log_message(self, *_args):
        pass


def paused_frame(page):
    return page.evaluate("""async () => {
        const frame = Sender.readPixels();
        if (!frame.pixels.some((value, index) => index % 4 < 3 && value > 0)) {
            throw new Error('The paused barcode is black');
        }
        return Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', frame.pixels)));
    }""")


def test_sender(browser, url):
    page = browser.new_page(viewport={"width": 390, "height": 760}, is_mobile=True, has_touch=True)
    page.route("**/prepared", lambda route: route.fulfill(
        body=b"".join(sha256(str(i).encode()).digest() for i in range(2000)),
        content_type="application/octet-stream",
    ))
    page.add_init_script("""window.LightRelayAndroid = {
        setSendFullscreen: enabled => {
            window.fullscreenRequests = (window.fullscreenRequests || 0) + 1;
            window.lightRelaySetFullscreen(enabled);
        },
    };""")
    page.goto(url)
    page.evaluate("lightRelaySetup(false, 'test.bin', 67, 15, 42, {})")
    page.wait_for_function("Sender.frameCount() > 0")
    canvas = page.locator("#sendCanvas")
    normal_width = canvas.bounding_box()["width"]
    page.locator("#btnPause").click()
    count = page.evaluate("Sender.frameCount()")
    frame = paused_frame(page)
    frozen = page.locator("#pausedCanvas")
    frame_label = page.locator("#hudSendFrames").inner_text()
    assert frame_label.startswith("已播 ") and "/" not in frame_label
    assert frozen.is_visible()
    assert page.evaluate("""async () => {
        const canvas = document.getElementById('pausedCanvas');
        const snapshot = canvas.getContext('2d').getImageData(0, 0, canvas.width, canvas.height);
        const digest = await crypto.subtle.digest('SHA-256', snapshot.data);
        return Array.from(new Uint8Array(digest));
    }""") == frame
    page.wait_for_timeout(300)
    assert frozen.is_visible() and page.evaluate("Sender.frameCount()") == count
    assert page.locator("#hudSendFrames").inner_text() == frame_label
    assert paused_frame(page) == frame

    page.locator("#btnFull").click()
    assert page.evaluate("window.fullscreenRequests") == 1
    assert page.locator("#btnFull").inner_text() == "退出全屏"
    assert canvas.bounding_box()["width"] > normal_width
    assert page.evaluate("Sender.isPaused()") and paused_frame(page) == frame

    page.set_viewport_size({"width": 760, "height": 390})
    page.wait_for_function("document.getElementById('sendCanvas').getBoundingClientRect().width > 400")
    code = canvas.bounding_box()
    controls = page.locator("#btnFull").bounding_box()
    assert code["x"] + code["width"] <= controls["x"]
    assert code["y"] >= 0 and code["y"] + code["height"] <= 390
    assert paused_frame(page) == frame

    page.evaluate("window.lightRelaySetFullscreen(false)")
    assert page.locator("#btnFull").inner_text() == "全屏"
    assert paused_frame(page) == frame
    page.locator("#btnPause").click()
    page.wait_for_function("(count) => !Sender.isPaused() && Sender.frameCount() !== count", arg=count)
    assert paused_frame(page) != frame
    assert not frozen.is_visible()
    page.close()


def test_receiver(browser, url):
    page = browser.new_page(viewport={"width": 390, "height": 340}, is_mobile=True, has_touch=True)
    page.add_init_script("""window.LightRelayAndroid = {
        receiveStatus: value => { window.receiveState = JSON.parse(value); },
        previewText: value => { window.receivedPreview = value; },
        append: value => { (window.exported ||= []).push(value); return true; },
        finish: () => { window.exportedComplete = true; return true; },
        writeFailed: () => { window.exportedFailed = true; },
        copyText: value => { window.copiedText = value; },
    };""")

    def initialize():
        page.evaluate("lightRelaySetup(true, '', 68, 15, -1, {}, true)")
        page.wait_for_function("window.receiveState && !receiveState.restoring")
        assert not page.evaluate("receiveState.active")
        assert page.locator("#camStage").is_visible()
        assert not page.locator("#btnClearProgress").is_visible()

    page.goto(url)
    initialize()
    page.evaluate("window.lightRelayReceive('start')")
    page.wait_for_function("receiveState.active")
    page.evaluate("window.lightRelayReceive('pause')")
    page.wait_for_function("receiveState.paused && !receiveState.active")

    page.evaluate("""async () => {
        await Sender.importFile(new File(['统一接收流程'], 'demo.txt'));
        Sender.setPaused(true);
        Receiver.lockMode(68);
        for (let i = 0; i < 32 && !receiveState.complete; i++) {
            Sender.stepFrame();
            const frame = Sender.grabFrame();
            Receiver.decodeImage(frame.pixels, frame.width, frame.height);
            await new Promise(resolve => setTimeout(resolve, 45));
        }
    }""")
    page.wait_for_function("receiveState.complete && receiveState.progress === 1000 && !receiveState.active")
    assert page.evaluate("receiveState.name === 'demo.txt' && receiveState.canCopy && !receiveState.canInstall")
    page.reload()
    initialize()
    assert page.evaluate("receiveState.complete && receiveState.total > 0")
    page.wait_for_function("window.receivedPreview === '统一接收流程'")
    page.evaluate("window.lightRelayReceive('copy')")
    page.wait_for_function("window.copiedText === '统一接收流程'")
    page.evaluate("window.lightRelayWriteReceived()")
    page.wait_for_function("window.exportedComplete || window.exportedFailed")
    assert page.evaluate("window.exportedComplete")
    assert b"".join(map(b64decode, page.evaluate("window.exported"))) == "统一接收流程".encode()

    page.evaluate("window.lightRelayReceive('clear')")
    page.wait_for_function("!receiveState.restoring && receiveState.progress === 0 && !receiveState.complete")
    assert page.evaluate("!receiveState.active && !receiveState.paused")
    page.reload()
    initialize()
    assert page.evaluate("receiveState.progress === 0 && !receiveState.complete")
    page.close()


def test_camera_frame_pipeline(browser, url):
    page = browser.new_page(viewport={"width": 390, "height": 340}, is_mobile=True, has_touch=True)
    page.add_init_script("""window.LightRelayAndroid = {
        receiveStatus: value => { window.receiveState = JSON.parse(value); },
    };""")
    page.goto(url)
    page.evaluate("""async () => {
        const scene = document.createElement('canvas');
        scene.width = 1280;
        scene.height = 720;
        const paint = scene.getContext('2d');
        paint.fillStyle = '#aaa';
        paint.fillRect(0, 0, scene.width, scene.height);
        const camera = scene.captureStream(15);
        navigator.mediaDevices.getUserMedia = async () => camera;
        window.scene = scene;
        window.cameraPaint = paint;
        await lightRelaySetup(true, '', 68, 10, -1, {}, true);
    }""")
    page.evaluate("window.lightRelayReceive('start')")
    page.wait_for_function("window.receiveState && receiveState.active")
    page.wait_for_function("receiveState.error.includes('暂未识别到彩色码')")
    page.wait_for_function("Sender.isReady()")
    page.evaluate("""async () => {
        const original = new Uint8Array(27000);
        crypto.getRandomValues(original);
        window.original = original;
        Sender.setMode(66);
        await Sender.importFile(new File([original], 'projection.bin'), 37);
        Sender.setPaused(true);
        for (let i = 0; i < 140 && !receiveState.complete; i++) {
            Sender.stepFrame();
            if (i % 5 !== 2) {
                cameraPaint.fillRect(0, 0, scene.width, scene.height);
                // The code is off center, where a square center crop would clip it.
                const code = document.getElementById('sendCanvas');
                cameraPaint.drawImage(code, 35, 110, 550, Math.round(550 * code.height / code.width));
            }
            await new Promise(resolve => setTimeout(resolve, 90));
        }
    }""")
    assert page.evaluate("receiveState.complete && receiveState.name === 'projection.bin'"), page.evaluate("Receiver.debug()")
    assert page.evaluate("""async () => {
        const bytes = new Uint8Array(await Receiver.lastFile().blob.arrayBuffer());
        return bytes.length === original.length && bytes.every((value, index) => value === original[index]);
    }""")
    page.close()


if __name__ == "__main__":
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets/cimbar"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(Handler, directory=assets))
    Thread(target=server.serve_forever, daemon=True).start()
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(
            executable_path=os.getenv("CHROMIUM_EXECUTABLE"),
            args=[
                "--no-sandbox", "--use-angle=swiftshader", "--enable-unsafe-swiftshader",
                "--use-fake-device-for-media-stream", "--use-fake-ui-for-media-stream",
            ],
        )
        url = f"http://127.0.0.1:{server.server_port}/index.html"
        test_sender(browser, url)
        test_receiver(browser, url)
        test_camera_frame_pipeline(browser, url)
        print("PASS: paused frame, portrait and landscape fullscreen, embedded receiver lifecycle and off-center camera-frame decode")
