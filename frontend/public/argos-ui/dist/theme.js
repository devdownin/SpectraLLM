// SPDX-License-Identifier: GPL-3.0-or-later
// Loaded in <head> without defer or async: the theme and language are set before the first paint.
// The choices live in cookies because the applications of one host differ by port, and
// localStorage is not shared between ports.
(function () {
  'use strict';
  var THEME_CHOICES = ['system', 'light', 'dark'];
  var LANG_CHOICES = ['en', 'fr'];
  var COOKIE_ATTRS = '; path=/; max-age=31536000; SameSite=Lax';

  function readCookie(name, allowed) {
    var re = new RegExp('(?:^|;\\s*)' + name + '=([^;]*)');
    var match = re.exec(document.cookie);
    return match && allowed.indexOf(match[1]) !== -1 ? match[1] : null;
  }

  function readTheme() {
    return readCookie('argos_theme', THEME_CHOICES) || 'system';
  }

  function syncColorSchemeMeta(choice) {
    var content = choice === 'system' ? 'light dark' : choice;
    var meta = document.querySelector('meta[name="color-scheme"]');
    if (!meta && document.head) {
      meta = document.createElement('meta');
      meta.name = 'color-scheme';
      document.head.appendChild(meta);
    }
    if (meta) meta.content = content;
  }

  function applyTheme(choice) {
    document.documentElement.setAttribute('data-theme', choice);
    syncColorSchemeMeta(choice);
  }

  function readLang() {
    var saved = readCookie('argos_lang', LANG_CHOICES);
    if (saved) return saved;
    var docLang = (document.documentElement.getAttribute('lang') || '').slice(0, 2).toLowerCase();
    return LANG_CHOICES.indexOf(docLang) !== -1 ? docLang : 'en';
  }

  function applyLang(lang) {
    document.documentElement.setAttribute('lang', lang);
  }

  window.argosTheme = {
    get: readTheme,
    set: function (choice) {
      if (THEME_CHOICES.indexOf(choice) === -1) throw new Error('Unknown theme: ' + choice);
      document.cookie = 'argos_theme=' + choice + COOKIE_ATTRS;
      applyTheme(choice);
      window.dispatchEvent(new CustomEvent('argos:themechange', { detail: { theme: choice } }));
    },
  };

  window.argosLang = {
    get: readLang,
    set: function (lang) {
      if (LANG_CHOICES.indexOf(lang) === -1) throw new Error('Unknown language: ' + lang);
      document.cookie = 'argos_lang=' + lang + COOKIE_ATTRS;
      applyLang(lang);
      window.dispatchEvent(new CustomEvent('argos:langchange', { detail: { lang: lang } }));
    },
  };

  applyTheme(readTheme());
  var savedLang = readCookie('argos_lang', LANG_CHOICES);
  if (savedLang) applyLang(savedLang);
})();
