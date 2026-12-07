from pathlib import Path
import os
from functools import partial
from http.server import ThreadingHTTPServer, SimpleHTTPRequestHandler
from threading import Thread
from playwright.sync_api import sync_playwright
root = Path(__file__).resolve().parents[1] / 'app/src/main/assets/cimbar'
class Handler(SimpleHTTPRequestHandler):
 def log_message(self,*args): pass
server=ThreadingHTTPServer(('127.0.0.1',0),partial(Handler,directory=str(root)))
Thread(target=server.serve_forever,daemon=True).start()
with sync_playwright() as p:
 browser=p.chromium.launch(executable_path=os.getenv('CHROMIUM_EXECUTABLE'),args=['--no-sandbox','--use-angle=swiftshader','--enable-unsafe-swiftshader'])
 page=browser.new_page()
 page.on('pageerror', lambda e: print('pageerror',e,flush=True))
 page.on('console', lambda m: print('console',m.text,flush=True) if m.type=='error' else None)
 page.goto(f'http://127.0.0.1:{server.server_port}/index.html')
 page.wait_for_function('window.Sender && Sender.isReady()',timeout=25000)
 print('initialized',flush=True)
 for mode in [68,66,67,4]:
  page.evaluate('''async mode => {
    await Receiver.resetTransfer();
    Sender.setMode(mode);
    let state=2468; const data=Uint8Array.from({length: 40000}, () => {
      state=(Math.imul(state,1664525)+1013904223)|0;return (state>>>23)&255;
    });
    window.testData=data;
    await Sender.importFile(new File([data], 'test.bin'));
    Sender.setPaused(true);
    Receiver.lockMode(mode);
  }''',mode)
  page.wait_for_timeout(350)
  result=page.evaluate('''async () => {
    for(let i=0;i<100;i++){
      Sender.stepFrame();
      if(i%5===1) continue;
      const frame=Sender.grabFrame();
      if(!frame) throw Error('no pixels');
      Receiver.decodeImage(frame.pixels,frame.width,frame.height);
      await new Promise(r=>setTimeout(r,30));
      let result=Receiver.lastFile();
      if(result){
        const out=new Uint8Array(await result.blob.arrayBuffer());
        return [i+1,result.mode,out.length,out.length===testData.length&&out.every((x,j)=>x===testData[j])];
      }
    }
    return Receiver.debug();
  }''')
  print(mode,result,flush=True)
  assert isinstance(result,list) and result[-1], result
 print('PASS',flush=True)
