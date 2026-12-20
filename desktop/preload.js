// Десктоп-сборка: перед стартом игры принудительно отключаем
// сенсорный (Android) интерфейс — управление только клавиатурой и мышью.
// Preload выполняется до любых скриптов страницы, localStorage общий.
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
