// Run by the build machine inside the app (TOPPLAYER_DEBUG_JS, every 4 s): add the test playlist, open Live TV, play
// the first channel and go full screen, then the second and third channel. The app saves screenshots meanwhile (TOPPLAYER_SNAPSHOTS).
(function () {
  var s = window.__s = (window.__s || 0) + 1;
  if (s === 1) { window.TPN.request(9001, 'pl.addDemo', JSON.stringify({ name: 'Testlijst' })); return 'demo'; }
  if (s === 4) { document.querySelector('#sidebar .sb-item[data-id="live"]').__onOk(); return 'live'; }
  if (s === 5) { window.TP.key('ok', 0); return 'preview'; }
  if (s === 6) { window.TP.key('ok', 0); return 'full'; }
  if (s === 12 || s === 17) { window.TP.key('down', 0); return 'next channel'; }
  if (s === 14) { window.TPN.request(9002, 'app.fullscreen', JSON.stringify({ on: true })); return 'full screen'; }
  return document.body.className;
})()
