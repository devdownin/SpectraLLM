// SPDX-License-Identifier: GPL-3.0-or-later
// Progressive enhancement for the ARGOS app switcher popover and mobile navigation drawer.
(function () {
  'use strict';

  function clamp(value, min, max) {
    return Math.min(Math.max(value, min), Math.max(min, max));
  }

  function positionFallback(trigger, panel) {
    var rect = trigger.getBoundingClientRect();
    var margin = 8;
    panel.style.position = 'fixed';
    panel.style.margin = '0';
    var panelRect = panel.getBoundingClientRect();
    var width = panelRect.width || 280;
    var height = panelRect.height || 260;
    var left = clamp(rect.left, margin, window.innerWidth - width - margin);
    var below = rect.bottom + margin;
    var top = below + height <= window.innerHeight - margin
      ? below
      : clamp(rect.top - height - margin, margin, window.innerHeight - height - margin);
    panel.style.left = left + 'px';
    panel.style.top = top + 'px';
    panel.style.right = 'auto';
    panel.style.bottom = 'auto';
  }

  function wireSwitcher(trigger) {
    var targetId = trigger.getAttribute('popovertarget') || trigger.getAttribute('aria-controls');
    if (!targetId) return;
    var panel = document.getElementById(targetId);
    if (!panel) return;

    var hasPopover = typeof panel.showPopover === 'function';
    var hasAnchor = typeof CSS !== 'undefined' && CSS.supports && CSS.supports('position-area', 'block-end');

    if (hasPopover) {
      panel.addEventListener('toggle', function (event) {
        var open = event.newState === 'open';
        trigger.setAttribute('aria-expanded', open ? 'true' : 'false');
        if (open && !hasAnchor) positionFallback(trigger, panel);
      });
    } else {
      panel.hidden = true;
      var closeManual = function () {
        if (panel.hidden) return;
        panel.hidden = true;
        trigger.setAttribute('aria-expanded', 'false');
      };
      trigger.addEventListener('click', function () {
        var nextOpen = panel.hidden;
        panel.hidden = !nextOpen;
        trigger.setAttribute('aria-expanded', nextOpen ? 'true' : 'false');
        if (nextOpen) positionFallback(trigger, panel);
      });
      document.addEventListener('click', function (event) {
        if (!panel.hidden && !panel.contains(event.target) && !trigger.contains(event.target)) {
          closeManual();
        }
      });
      document.addEventListener('keydown', function (event) {
        if (event.key === 'Escape' && !panel.hidden) {
          closeManual();
          trigger.focus();
        }
      });
    }
  }

  function wireDrawer(trigger) {
    var targetId = trigger.getAttribute('aria-controls') || trigger.getAttribute('data-ar-drawer');
    if (!targetId) return;
    var dialog = document.getElementById(targetId);
    if (!dialog || typeof dialog.showModal !== 'function') return;
    var panel = dialog.querySelector('.ar-drawer-panel') || dialog.firstElementChild;

    trigger.addEventListener('click', function () {
      if (dialog.open) {
        dialog.close();
      } else {
        dialog.showModal();
        trigger.setAttribute('aria-expanded', 'true');
      }
    });

    dialog.addEventListener('close', function () {
      trigger.setAttribute('aria-expanded', 'false');
    });

    dialog.addEventListener('click', function (event) {
      if (panel && !panel.contains(event.target)) {
        dialog.close();
      }
    });

    dialog.querySelectorAll('a[href]').forEach(function (link) {
      link.addEventListener('click', function () {
        if (dialog.open) dialog.close();
      });
    });
  }

  function init() {
    document.querySelectorAll('[data-ar-switcher]').forEach(wireSwitcher);
    document.querySelectorAll('[data-ar-drawer]').forEach(wireDrawer);
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
})();
