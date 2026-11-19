"""Run after ./gradlew :desktopApp:exportMcpLaunch using a JCEF-enabled JBR."""

import base64
import json
import os
import re
import select
import subprocess
import tempfile
import time
from pathlib import Path

FIXTURE = """<!doctype html><meta charset="utf-8"><title>Nested scroll test</title>
<style>
body { min-height: 2500px; }
#popup { position: fixed; left: 40px; top: 80px; width: 480px; height: 340px; overflow: auto; background: white; }
#results { height: 120px; overflow: auto; }
#wide { width: 240px; overflow: auto; }
#wide > div { width: 1000px; }
.popup-spacer { height: 700px; }
</style>
<section id="popup" role="dialog" aria-label="Results popup">
  <section id="results" aria-label="Load more list">
    <div style="height: 500px">Initial results</div>
    <button id="more">More results</button>
  </section>
  <section id="wide" aria-label="Wide panel"><div>Wide content</div></section>
  <div class="popup-spacer"></div>
  <button id="bottom">Popup footer</button>
</section>
<script>
const results = document.querySelector('#results');
window.loaded = 0;
results.addEventListener('scroll', () => {
  if (!window.loaded && results.scrollTop + results.clientHeight >= results.scrollHeight - 2) {
    ++window.loaded;
    const item = document.createElement('div');
    item.style.height = '200px';
    item.textContent = 'Loaded result';
    results.append(item);
  }
});
</script>"""


INPUT_FIXTURE = """<!doctype html><meta charset="utf-8"><title>Browser input test</title>
<style>
button { margin: 8px; min-height: 42px; }
#cover { position: fixed; background: white; z-index: 4; }
</style>
<input id="note" aria-label="Note">
<button id="dialog" onmousedown="window.answer = confirm('Continue?')">Open confirm</button>
<button id="prompt-button" onclick="window.promptAnswer = prompt('Enter your name', 'Guest')">Open prompt</button>
<button id="alert-button" onclick="alert('Finished'); window.dismissed = true">Open alert</button>
<button id="source">Drag source</button><button id="target">Drag target</button>
<button id="covered">Covered after hover</button>
<script>
window.clicks = 0;
window.keys = [];
window.dragMoves = 0;
window.drop = '';
note.addEventListener('click', () => ++window.clicks);
note.addEventListener('keydown', e => keys.push([e.type, e.code, e.shiftKey]));
note.addEventListener('keyup', e => keys.push([e.type, e.code, e.shiftKey]));
document.addEventListener('mousemove', e => { if (e.buttons === 1) ++window.dragMoves; });
document.addEventListener('mouseup', e => { window.drop = e.target.id; });
covered.addEventListener('mouseover', () => {
  const box = covered.getBoundingClientRect();
  const cover = document.createElement('div');
  cover.id = 'cover';
  Object.assign(cover.style, {left: box.left + 'px', top: box.top + 'px',
    width: box.width + 'px', height: box.height + 'px'});
  document.body.append(cover);
}, {once: true});
covered.addEventListener('click', () => ++window.clicks);
</script>"""


class Mcp:
    def __init__(self, process):
        self.process = process
        self.counter = 0

    def request(self, name, **arguments):
        self.counter += 1
        request = {"jsonrpc": "2.0", "id": self.counter, "method": "tools/call",
                   "params": {"name": name, "arguments": arguments}}
        self.process.stdin.write((json.dumps(request) + "\n").encode())
        self.process.stdin.flush()
        if not select.select([self.process.stdout], [], [], 40)[0]:
            raise TimeoutError(f"{name}: {arguments}")
        line = self.process.stdout.readline()
        assert line, f"MCP exited while running {name}"
        return json.loads(line)["result"]

    def call(self, name, **arguments):
        result = self.request(name, **arguments)
        message = result["content"][0]["text"]
        assert not result["isError"], message
        return message

    def assert_png(self):
        result = self.request("browser_observe", kind="screenshot")
        assert not result["isError"], result
        image = result["content"][0]
        assert image["mimeType"] == "image/png"
        data = base64.b64decode(image["data"])
        assert data.startswith(b"\x89PNG\r\n\x1a\n")
        assert int.from_bytes(data[16:20], "big") > 0
        assert int.from_bytes(data[20:24], "big") > 0

    def act(self, action, **arguments):
        result = self.call("browser_act", action=action, **arguments)
        assert result.startswith("ok"), result
        return result

    def positions(self):
        return json.loads(self.call("browser_eval", expression=(
            "JSON.stringify({page: window.scrollY, popup: document.querySelector('#popup').scrollTop, "
            "list: document.querySelector('#results').scrollTop, "
            "wide: document.querySelector('#wide').scrollLeft, loaded: window.loaded})"
        )))

    def wait_for_load(self):
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            positions = self.positions()
            if positions["loaded"] == 1:
                return positions
            time.sleep(.05)
        raise AssertionError("list did not load more content")


def ref(snapshot, name):
    match = re.search(r'refid: "(r\d+)"\n\s+text: "' + re.escape(name) + '"', snapshot)
    assert match, snapshot
    return match[1]


def verify(client, url):
    client.call("browser_navigate", url=url)
    snapshot = client.call("browser_snapshot", mode="clean", interactive=True)
    popup = ref(snapshot, "Results popup")
    results = ref(snapshot, "Load more list")
    wide = ref(snapshot, "Wide panel")
    footer = ref(snapshot, "Popup footer")
    zero = {"page": 0, "popup": 0, "list": 0, "wide": 0, "loaded": 0}
    assert client.positions() == zero

    client.act("scroll", dy=250)
    assert client.positions() == dict(zero, page=250)

    client.act("scroll", refid=popup, dy=50)
    assert client.positions() == dict(zero, page=250, popup=50)

    client.act("scroll", refid=results, dy=2000)
    loaded = client.wait_for_load()
    assert loaded["list"] > 0 and loaded == dict(zero, page=250, popup=50, list=loaded["list"], loaded=1)

    client.act("scroll", refid=wide, dx=100)
    assert client.positions() == dict(loaded, wide=100)

    client.act("scroll", refid=results, dy=2000)
    bottom = client.positions()
    assert bottom["list"] > loaded["list"]
    assert "unchanged" in client.act("scroll", refid=results, dy=2000)
    assert client.positions() == bottom

    client.act("scroll_to", refid=footer)
    after = client.positions()
    assert after["popup"] > bottom["popup"]
    assert after == dict(bottom, popup=after["popup"])
    print("Passed: document, popup, load-more list, horizontal and boundary scrolls, and scroll_to.")


def verify_input(client, url):
    snapshot = client.call("browser_navigate", url=url)
    note = ref(snapshot, "Note")
    dialog = ref(snapshot, "Open confirm")
    prompt = ref(snapshot, "Open prompt")
    alert = ref(snapshot, "Open alert")
    source = ref(snapshot, "Drag source")
    target = ref(snapshot, "Drag target")
    covered = ref(snapshot, "Covered after hover")

    client.call("browser_act", action="type", refid=note, text="中文🙂a", delayMs=1)
    assert json.loads(client.call("browser_get", refid=note))["value"] == "中文🙂a"
    client.call("browser_act", action="press", refid=note, key="Shift+ArrowLeft")
    assert client.call("browser_eval", expression="JSON.stringify(window.keys)") == (
        '[["keydown","ArrowLeft",true],["keyup","ArrowLeft",true]]'
    )
    assert client.call("browser_eval", expression="note.selectionStart < note.selectionEnd") == "true"
    assert client.call("browser_eval", expression="window.clicks") == "0"

    drag = client.call("browser_act", action="drag", startRefid=source, endRefid=target)
    assert drag.startswith("sent"), drag
    assert int(client.call("browser_eval", expression="window.dragMoves")) > 0
    assert client.call("browser_eval", expression="window.drop") == "target"

    result = client.call("browser_act", action="click", refid=covered)
    assert "click intercepted" in result, result
    assert client.call("browser_eval", expression="window.clicks") == "0"
    assert "condition met" in client.call("browser_act", action="wait_for", selector="#cover", state="visible")

    result = client.call("browser_act", action="click", refid=dialog)
    assert "JavaScript dialog opened" in result, result
    assert "dialog handled" == client.call("browser_act", action="dialog", accept=True)
    assert client.call("browser_eval", expression="window.answer") == "true"

    result = client.call("browser_act", action="click", refid=dialog)
    assert "JavaScript dialog opened" in result, result
    assert "dialog handled" == client.call("browser_act", action="dialog", accept=False)
    assert client.call("browser_eval", expression="window.answer") == "false"

    result = client.call("browser_act", action="click", refid=prompt)
    assert "JavaScript dialog opened" in result, result
    assert "dialog handled" == client.call("browser_act", action="dialog", accept=True, promptText="章鱼")
    assert client.call("browser_eval", expression="window.promptAnswer") == "章鱼"

    result = client.call("browser_act", action="click", refid=alert)
    assert "JavaScript dialog opened" in result, result
    assert "dialog handled" == client.call("browser_act", action="dialog", accept=True)
    assert client.call("browser_eval", expression="window.dismissed") == "true"
    client.act("click", refid=source)
    client.assert_png()
    print("Passed: confirm accept/cancel, prompt text, alert acknowledgement, subsequent pointer input, and PNG screenshots.")
    print("Passed: Unicode typing, key chords, drag, hover interception and selector wait.")


def main():
    launcher = Path(__file__).resolve().parents[1] / "build/mcp/run-mcp-server.sh"
    with tempfile.TemporaryDirectory(prefix="kbrowser-scroll-", ignore_cleanup_errors=True) as directory:
        root = Path(directory)
        page = root / "nested.html"
        page.write_text(FIXTURE)
        inputs = root / "inputs.html"
        inputs.write_text(INPUT_FIXTURE)
        with (root / "mcp.log").open("w+") as log:
            env = dict(os.environ, JAVA_TOOL_OPTIONS=os.environ.get("JAVA_TOOL_OPTIONS", "") + " -Duser.home=" + directory)
            process = subprocess.Popen(["bash", launcher], stdin=subprocess.PIPE,
                                       stdout=subprocess.PIPE, stderr=log, env=env)
            try:
                for _ in range(150):
                    if "page ready" in (root / "mcp.log").read_text():
                        break
                    if process.poll() is not None:
                        raise RuntimeError("MCP exited before opening a page")
                    time.sleep(.2)
                else:
                    raise TimeoutError("MCP page startup")
                client = Mcp(process)
                verify(client, page.as_uri())
                verify_input(client, inputs.as_uri())
            except Exception:
                log.seek(0)
                print(log.read())
                raise
            finally:
                process.terminate()
                try:
                    process.wait(timeout=8)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()


if __name__ == "__main__":
    main()
