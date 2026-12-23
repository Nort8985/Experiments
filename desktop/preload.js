// Десктоп-сборка: перед стартом игры принудительно отключаем
// сенсорный (Android) интерфейс — управление только клавиатурой и мышью.
// Preload выполняется до любых скриптов страницы, localStorage общий.
//
// Мультиплеер: игра общается с сетью через main-процесс (браузерные
// ограничения file:// не действуют). Это десктоп-аналог URL-перехвата в
// Android — здесь канал IPC, не JS-мост в WebView.
try {
  const { ipcRenderer } = require('electron');
  window.mp = {
    hostStart: () => ipcRenderer.invoke('mp:host-start'),
    hostStop: () => { try { ipcRenderer.send('mp:host-stop'); } catch (e) { /* ignore */ } },
    connectByCode: (code, name, sk) => ipcRenderer.invoke('mp:connect-code', { code, name, sk }),
    send: (obj) => { try { ipcRenderer.send('mp:send', obj); } catch (e) { /* ignore */ } },
    onEvent: (cb) => { ipcRenderer.on('mp:event', (_e, ev) => cb(ev)); },
    close: () => { try { ipcRenderer.send('mp:close'); } catch (e) { /* ignore */ } }
  };
} catch (e) {
  // electron недоступен — игра запустится без мультиплеера
}
try {
  const KEY = 'spider_swing_ow_v2';
  let s = {};
  try {
    s = JSON.parse(localStorage.getItem(KEY) || 'null') || {};
  } catch (e) {
    s = {};
  }
  if (typeof s !== 'object' || s === null) s = {};
  s.showTouch = 'off';
  localStorage.setItem(KEY, JSON.stringify(s));
} catch (e) {
  // localStorage недоступен — игра запустится с настройками по умолчанию
}
