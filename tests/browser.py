"""Run against Vite (VITE_LOCAL_PEER=1) and a local PeerServer on port 9000."""
import os
from playwright.sync_api import sync_playwright


def click(page, name):
    page.get_by_role("button", name=name, exact=True).click()


with sync_playwright() as pw:
    browser = pw.chromium.launch(args=["--allow-loopback-in-peer-connection", "--disable-features=WebRtcHideLocalIpsWithMdns"], executable_path=os.getenv("CHROMIUM") or None)
    host, viewer = (browser.new_page(viewport={"width":390,"height":844}) for i in range(2))
    for page in [host, viewer]:
        page.set_default_timeout(12000)
        page.on("pageerror", lambda e: print("Browser error", e))
        page.goto("http://127.0.0.1:5173/")
        page.get_by_text("Ваш ID · В сети").wait_for()
        assert page.evaluate("document.body.scrollWidth <= innerWidth")
    host.evaluate("""() => {
      window.writes = 0;
      const write = WritableStreamDefaultWriter.prototype.write;
      WritableStreamDefaultWriter.prototype.write = function(value) {
        if (value instanceof VideoFrame) window.writes++;
        return write.call(this,value);
      };
      const src = window.src = document.createElement('canvas');
      src.width=400; src.height=200;
      const ctx = src.getContext('2d');
      window.redTimer=setInterval(()=>{ctx.fillStyle='red';ctx.fillRect(0,0,500,500)},35);
      navigator.mediaDevices.getDisplayMedia=async()=>window.raw=src.captureStream(25);
    }""")
    viewer.get_by_label("ID устройства", exact=True).fill(host.locator(".number").inner_text())
    click(viewer, "Подключиться")
    click(host, "Разрешить")
    click(host, "Показать экран")
    host.wait_for_function('document.querySelector(".studio canvas")?.width===400')
    assert not viewer.locator("video").count()
    rect = host.locator(".studio canvas").bounding_box()

    def move(v):
        host.mouse.move(rect["x"]+rect["width"]*v, rect["y"]+rect["height"]*v)

    move(.25)
    host.mouse.down()
    move(.75)
    host.mouse.up()
    if os.getenv("SD_ECONOMY") == "1":
        host.get_by_role("checkbox", name="Экономия трафика", exact=False).check()
    host.get_by_role("checkbox", name="Приоритет чёткости текста").check()
    click(host, "Начать показ")
    viewer.wait_for_function('document.querySelector("video")?.videoWidth===400')
    viewer.evaluate("""() => {
      const c = document.createElement('canvas');
      c.width=400; c.height=200;
      const ctx=c.getContext('2d');
      window.textPixels = () => {
        ctx.drawImage(document.querySelector('video'),0,0);
        const pixels = ctx.getImageData(20,90,70,20).data;
        let contrast = 0;
        for (let i=1; i<pixels.length; i+=4) if (pixels[i]>110) contrast++;
        return contrast;
      };
      window.pixel = x => {
        ctx.drawImage(document.querySelector('video'),0,0);
        return [...ctx.getImageData(x,100,1,1).data];
      };
    }""")
    viewer.wait_for_function("pixel(10)[0]>200")
    assert viewer.evaluate("pixel(200)[0]<40")
    print("WebRTC decoded pixels",viewer.evaluate("[pixel(10),pixel(200)]"))
    # Let motion analysis enter idle. A single final change must not be lost.
    host.wait_for_timeout(1400)
    start = host.evaluate("writes")
    host.wait_for_timeout(2000)
    writes = host.evaluate("writes") - start
    print("VideoFrame writes in two idle seconds", writes)
    if os.getenv("SD_ECONOMY") != "1" and start > 0:
        assert 0 < writes <= 35
    assert viewer.evaluate("textPixels()") < 10
    document_mode = host.get_by_role("checkbox", name="Чёткий документ", exact=False)
    layer = viewer.locator(".document-layer")
    assert not layer.is_visible()
    document_mode.check()
    layer.wait_for(state="visible")
    assert layer.evaluate("el => [el.width,el.height]") == [400,200]
    assert layer.evaluate("el=>[...el.getContext('2d').getImageData(200,100,1,1).data]") == [16,24,44,255]
    click(host, "Показать лупу")
    lens = viewer.get_by_label("Увеличенный фрагмент")
    lens.wait_for(state="visible")
    viewer.evaluate("""() => {
      window.lensPixel = x => [...document.querySelector('.focus-lens canvas')
        .getContext('2d').getImageData(x,48,1,1).data];
    }""")
    assert viewer.evaluate("lensPixel(96)") == [16,24,44,255]
    host.get_by_label("По горизонтали").press("Home")
    viewer.wait_for_function("lensPixel(10)[0]>200")
    assert viewer.evaluate("lensPixel(150)") == [16,24,44,255]
    click(host,"Выключить лупу")
    lens.wait_for(state="hidden")
    assert viewer.evaluate("lensPixel(10)") == [0,0,0,0]
    click(host,"Показать лупу")
    lens.wait_for(state="visible")
    host.get_by_label("По горизонтали").press("Home")
    viewer.wait_for_function("lensPixel(10)[0]>200")
    assert viewer.evaluate("document.body.scrollWidth <= innerWidth")
    assert host.evaluate("document.body.scrollWidth <= innerWidth")
    # A cursor and a short line of text outside the mask must survive an idle interval.
    host.evaluate("""() => {
      clearInterval(redTimer);
      const ctx = src.getContext('2d');
      ctx.fillStyle = 'white'; ctx.fillRect(7,94,7,12);
      ctx.font = '13px sans-serif'; ctx.fillText('Текст 123', 20, 105);
      raw.getVideoTracks()[0].requestFrame();
    }""")
    viewer.wait_for_function("pixel(10)[1]>170 && textPixels()>30")
    viewer.wait_for_function("lensPixel(10)[1]>170")
    expected = host.evaluate("""() => [...document.querySelector('.ink-stage canvas')
        .getContext('2d').getImageData(0,52,192,96).data]""")
    actual = lens.evaluate("el => [...el.getContext('2d').getImageData(0,0,192,96).data]")
    assert actual == expected
    print("Lossless lens pixels and mask verified")
    viewer.wait_for_function("""() => document.querySelector('.document-layer')
      .getContext('2d').getImageData(10,100,1,1).data[1]>170""")
    full = host.evaluate("""() => document.querySelector('.ink-stage canvas').toDataURL()""")
    assert layer.evaluate("el => el.toDataURL()") == full
    host.get_by_text("Блоков доставлено", exact=False).wait_for()
    # The one-shot update above reached both peers. Keep this synthetic
    # capture alive during the toggle test: Chrome can mute an idle canvas.
    # A real mute must still pause the share and disable the extra layer.
    host.evaluate("""() => {
      const ctx=src.getContext('2d');
      window.redTimer=setInterval(()=>{
        ctx.fillStyle="red"; ctx.fillRect(0,0,1,1);
        raw.getVideoTracks()[0].requestFrame();
      }, 100);
    }""")
    document_mode.uncheck()
    layer.wait_for(state="hidden")
    document_mode.check()
    layer.wait_for(state="visible")
    assert layer.evaluate("el => el.toDataURL()") == full
    print("All document pixels and mask verified")
    print("Bright text pixels received", viewer.evaluate("textPixels()"))
    assert viewer.evaluate("pixel(200)[0]<40")
    host.evaluate("""() => {
      clearInterval(redTimer);
      const ctx = src.getContext('2d');
      ctx.fillStyle = 'blue'; ctx.fillRect(0,0,400,200);
      raw.getVideoTracks()[0].requestFrame();
    }""")
    viewer.wait_for_function('pixel(10)[2]>200')
    assert viewer.evaluate("pixel(200)[2]<80")
    layer.wait_for(state="hidden")
    print("Large update fell back to video")
    host.evaluate("""() => {
      const ctx=src.getContext('2d');
      window.redTimer=setInterval(()=>{ctx.fillStyle='red';ctx.fillRect(0,0,500,500)},35);
    }""")
    viewer.wait_for_function('pixel(10)[0]>200')
    layer.wait_for(state="visible")
    click(host, "Пауза")
    layer.wait_for(state="hidden")
    assert layer.evaluate("el=>el.width") == 1
    viewer.wait_for_function("pixel(10)[0]<20")
    lens.wait_for(state="hidden")
    assert viewer.evaluate("lensPixel(10)") == [0,0,0,0]
    click(host, "Продолжить показ")
    assert not lens.is_visible()
    assert not document_mode.is_checked()
    viewer.wait_for_function("pixel(10)[0]>200")
    host.evaluate("src.width=480")
    viewer.wait_for_function("pixel(10)[0]<20")
    click(host, "Закрыть показ")
    assert host.evaluate('raw.getTracks().every(t=>t.readyState==="ended")')
    click(host, "Завершить сеанс")
    viewer.get_by_text("Ваш ID · В сети").wait_for()
    browser.close()
    print("PASS")
