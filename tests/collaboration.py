"""Cross-feature regression. Start loopback.cjs and Vite with VITE_LOCAL_PEER=1."""
from pathlib import Path
import os
from playwright.sync_api import sync_playwright


def click(page, label):
    page.get_by_role("button", name=label, exact=True).click()


def draw(author, observer, color):
    click(author, "Рисовать")
    surface = author.locator(".ink-surface")
    author.wait_for_function("""() => {
      const el = document.querySelector('.ink-surface[data-drawing=true]');
      if (!el) return false;
      const box = el.getBoundingClientRect();
      return el.contains(document.elementFromPoint(box.x+box.width*.2, box.y+box.height*.25));
    }""")
    box = surface.bounding_box()
    author.mouse.move(box["x"] + .2 * box["width"], box["y"] + .25 * box["height"])
    author.mouse.down()
    author.mouse.move(box["x"] + .8 * box["width"], box["y"] + .65 * box["height"], steps=12)
    author.mouse.up()
    selector = f".ink-{color} path"
    observer.locator(selector).first.wait_for(state="attached")
    observer.wait_for_function("""selector => document.querySelector(selector)?.getAttribute('d').split(' ').length > 8""", arg=selector)


url = os.getenv("TEST_URL", "http://127.0.0.1:5173/")
tickets = os.getenv("TEST_TURN_CODES", "").split()
if tickets and (not url.startswith("https://") or len(tickets) != 2):
    raise ValueError("Provide the trusted HTTPS URL and one TURN invite per participant")

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv("CHROMIUM") or None, args=[
        "--allow-loopback-in-peer-connection", "--disable-features=WebRtcHideLocalIpsWithMdns",
        "--use-fake-device-for-media-stream", "--use-fake-ui-for-media-stream"])
    host, viewer = [browser.new_page(viewport={"width":390,"height":844}) for i in range(2)]
    errors = []
    for page in [host, viewer]:
        page.set_default_timeout(12000)
        page.on("pageerror", lambda exc: errors.append(str(exc)))
        if tickets:
            page.add_init_script("""window.pcs = [];
              window.RTCPeerConnection = class extends RTCPeerConnection {
                constructor(opts) {
                  super({...opts, iceTransportPolicy:'relay'});
                  pcs.push(this);
                }
              };""")
        page.goto(url)
        page.get_by_text("Ваш ID · В сети").wait_for()
        if tickets:
            page.get_by_title("Мой профиль").click()
            page.get_by_label("Одноразовый код TURN").fill(tickets[int(page == viewer)])
            click(page, "Подключить TURN")
            page.get_by_text("Доступен до", exact=False).wait_for()
            page.get_by_title("Закрыть", exact=True).click()
        page.evaluate("""() => {
          window.mics = [];
          const capture = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
          navigator.mediaDevices.getUserMedia = async options => {
            const stream = await capture(options);
            mics.push(...stream.getAudioTracks());
            return stream;
          };
          const canvas = document.createElement('canvas');
          canvas.width = 640; canvas.height = 360;
          const ctx = canvas.getContext("2d");
          setInterval(() => { ctx.fillStyle = '#e33';ctx.fillRect(0,0,640,360) }, 50);
          navigator.mediaDevices.getDisplayMedia = async () => window.raw = canvas.captureStream(20);
        }""")
    viewer.get_by_label("ID устройства", exact=True).fill(host.locator(".number").inner_text())
    click(viewer, "Подключиться")
    click(host, "Разрешить")
    click(host, "Показать экран")
    click(host, "Начать показ")
    viewer.wait_for_function("document.querySelector('video')?.videoWidth > 0")
    click(host, "Позвонить")
    click(viewer, "Отклонить")
    host.get_by_text("Вызов отклонён").wait_for()
    assert all(p.evaluate("mics.length === 0") for p in (host, viewer))
    click(viewer, "Позвонить")
    click(host, "Ответить")
    for page in (host,viewer):
        page.wait_for_function("document.querySelector('audio')?.srcObject?.getAudioTracks()[0]?.readyState==='live' && mics[0]?.enabled")
        assert page.evaluate("document.body.scrollWidth <= innerWidth")
    if tickets:
        for page in (host, viewer):
            page.wait_for_function("""async () => {
              const active = pcs.filter(pc => pc.connectionState === "connected");
              if (active.length < 3) return false;
              for (const pc of active) {
                const report = await pc.getStats();
                const pair = [...report.values()].find(s => s.type === 'transport' && s.selectedCandidatePairId);
                const id = report.get(pair?.selectedCandidatePairId)?.localCandidateId;
                if (report.get(id)?.candidateType !== 'relay') return false;
              }
              return true;
            }""")
        print("Verified relay candidates on both sides for data, video and voice")
    click(host, "Выключить микрофон")
    viewer.get_by_text("Собеседник выключил микрофон", exact=False).wait_for()
    assert host.evaluate("!mics[0].enabled")
    click(host, "Включить микрофон")
    print("Audio connected, mute and rejection verified")
    click(viewer,"Статистика видео")
    viewer.wait_for_function("""() => {
      const rate=document.querySelector('.video-metrics dd');
      return rate && Number.isFinite(Number(rate.textContent));
    }""")
    click(viewer,"Статистика видео")
    print("Live receiver metrics verified")
    if not tickets and viewer.evaluate("'jitterBufferTarget' in RTCRtpReceiver.prototype"):
        # Inject only counter data. The actual receiver, setter and UI remain live.
        viewer.evaluate("""() => {
          const read = RTCPeerConnection.prototype.getStats;
          let packets = 100000;
          window.testJitter = .035;
          RTCPeerConnection.prototype.getStats = async function(...args) {
            const report = await read.apply(this,args);
            const copy = new Map(report);
            for (const [id,s] of report) if (s.type === "inbound-rtp" && s.kind === "video") {
              copy.set(id,{...s, jitter:window.testJitter, packetsReceived:packets+=100,
                packetsLost:0,freezeCount:0});
            }
            return copy;
          };
          window.restoreStats = () => {RTCPeerConnection.prototype.getStats = read};
        }""")
        # Adapt even while the panel is closed.
        viewer.wait_for_timeout(3500)
        click(viewer,"Статистика видео")
        target = viewer.locator(".video-metrics dt",has_text="Буфер, запрос").locator("..").locator("dd")
        target.get_by_text("40 мс",exact=True).wait_for()
        viewer.evaluate("window.testJitter = .002")
        target.get_by_text("30 мс",exact=True).wait_for()
        viewer.evaluate("restoreStats()")
        click(viewer,"Статистика видео")
        print("Simulated jitter rise and recovery verified")
    draw(viewer, host, "helper")
    draw(host, viewer, "owner")
    click(viewer, "Отменить штрих")
    host.locator(".ink-helper path").first.wait_for(state="detached")
    assert host.locator(".ink-owner path").count() == 2
    print("Bidirectional ink verified")
    click(viewer,"Указка")
    viewer.locator(".ink-surface").click()
    dot = host.locator('[data-pointer="peer"]')
    dot.wait_for(state="attached")
    dot.wait_for(state="detached",timeout=3500)
    assert host.locator(".ink-owner path").count() == 2
    print("Pointer delivery and expiry verified")
    payload = bytes(range(256))*4096 + b'abc'
    viewer.locator("input[type=file]:not([webkitdirectory])").set_input_files({"name":"transfer.bin","mimeType":"application/octet-stream","buffer":payload})
    click(host,"Принять файл")
    with host.expect_download() as info:
        host.get_by_role("link", name="Скачать файл").click()
    assert Path(info.value.path()).read_bytes() == payload
    print("File bytes verified",len(payload))
    click(host, "Убрать файл")
    from tempfile import TemporaryDirectory
    import zipfile
    with TemporaryDirectory() as root:
        base = Path(root) / "Проект"
        for name in ["один", "два"]:
            (base / name).mkdir(parents=True)
            (base / name / "example.txt").write_text(name)
        viewer.locator("input[webkitdirectory]").set_input_files(str(base))
        click(host, "Принять файл")
        with host.expect_download() as archive:
            host.get_by_role("link", name="Скачать файл").click()
        with zipfile.ZipFile(archive.value.path()) as z:
            assert z.testzip() is None
            for name in ["один", "два"]:
                assert z.read(f"Проект/{name}/example.txt").decode() == name
        click(host, "Убрать файл")
        print("Nested ZIP verified")
    if os.getenv("SD_STREAM_TEST") == "1":
        host.set_default_timeout(120000)
        # Exercise the real WritableFileStream API via origin-private storage.
        # Only the OS picker itself is replaced for unattended runs.
        host.evaluate("""async () => {
          const root=await navigator.storage.getDirectory();
          window.saved = await root.getFileHandle('stream.bin', {create:true});
          window.showSaveFilePicker = async () => window.saved;
        }""")
        viewer.evaluate("""() => {
          const data = new DataTransfer();
          const block = new Uint8Array(1024*1024);
          for (let i=0; i<block.length; i++) block[i]=i%251;
          data.items.add(new File([...Array(40).fill(block), new Uint8Array([5,6,7])], 'stream.bin'));
          const input=document.querySelector('input[type=file]:not([webkitdirectory])');
          input.files=data.files;
          input.dispatchEvent(new Event('change', {bubbles:true}));
        }""")
        click(host,"Принять файл")
        host.get_by_text("Файл сохранён · SHA-256 совпал").wait_for()
        assert host.evaluate("""async () => {
          const f=await saved.getFile();
          if(f.size!==40*1024*1024+3) return false;
          for(let i=0;i<40;i++) {
            const b=new Uint8Array(await f.slice(i*1048576,(i+1)*1048576).arrayBuffer());
            if(!b.every((v,n)=>v===n%251)) return false;
          }
          return String(new Uint8Array(await f.slice(-3).arrayBuffer()))==='5,6,7';
        }""")
        print("WebRTC disk stream verified 41943043 bytes")
    click(host,"Пауза")
    viewer.locator(".ink-owner path").first.wait_for(state="detached")
    assert viewer.evaluate("mics[0].enabled")
    click(host,"Продолжить показ")
    click(host,"Завершить звонок")
    for p in (host,viewer):
        p.wait_for_function("mics[0].readyState==='ended'")
    click(host,"Завершить сеанс")
    viewer.get_by_text("Ваш ID · В сети").wait_for()
    assert host.evaluate("raw.getTracks().every(t => t.readyState === 'ended')")
    assert not errors, errors
    print("PASS")
    browser.close()
