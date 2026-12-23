// Run with: node app/src/test/js/yt_ads_test.js   (the advert script against a stand-in YouTube player)
'use strict';
const fs = require('fs'), path = require('path'), assert = require('assert'), vm = require('vm');
const dir = path.join(__dirname, '../../main/assets');
const rules = JSON.parse(fs.readFileSync(path.join(dir, 'yt_rules.json')));
const code = fs.readFileSync(path.join(dir, 'yt_ads.js'), 'utf8').replace('/*RULES*/null', JSON.stringify(rules));

function start(video) {
  const classes = new Set();
  const player = {
    classList: { contains: c => classes.has(c), add: c => classes.add(c), remove: c => classes.delete(c) },
    className: '', video, querySelector() { return this.video; }, querySelectorAll() { return []; },
  };
  let tick;
  const doc = {
    readyState: 'loading', head: { appendChild() { } }, addEventListener() { }, createElement: () => ({}),
    querySelector: () => player,
  };
  const w = { document: doc, location: { href: 'x', pathname: '/watch', search: '' }, performance, JSON, Date, console,
    setInterval: f => { tick = f; }, setTimeout, MutationObserver: class { observe() { } }, WeakMap, Proxy, Reflect };
  w.window = w;
  vm.runInNewContext(code, w);
  return { player, tick: () => tick(), ad: on => on ? classes.add(rules.adClass[0]) : classes.delete(rules.adClass[0]) };
}
const video = o => Object.assign({ muted: false, playbackRate: 1, duration: 30, currentTime: 0, paused: false, readyState: 4, addEventListener() { } }, o);

{ // The speed chosen before the advert comes back, on the same player.
  const v = video({ playbackRate: 1.5 }), y = start(v);
  y.tick(); y.ad(true); v.playbackRate = 1; y.tick();            // YouTube drops to normal speed for its advert
  assert.strictEqual(v.playbackRate, 16); assert.strictEqual(v.muted, true);
  y.ad(false); y.tick();
  assert.strictEqual(v.playbackRate, 1.5); assert.strictEqual(v.muted, false);
}
{ // A different, muted player takes over during the advert: it is left muted and at its own speed.
  const a = video({ playbackRate: 1.5 }), b = video({ muted: true, playbackRate: 1.25 }), y = start(a);
  y.tick(); y.ad(true); y.tick(); y.player.video = b; y.ad(false); y.tick();
  assert.strictEqual(b.muted, true); assert.strictEqual(b.playbackRate, 1.25);
  assert.strictEqual(a.playbackRate, 1.5); assert.strictEqual(a.muted, false);
}
{ // Muted by the user beforehand: still muted afterwards. Changed since: left alone.
  const v = video({ muted: true }), y = start(v);
  y.tick(); y.ad(true); y.tick(); v.playbackRate = 2; y.ad(false); y.tick();
  assert.strictEqual(v.muted, true); assert.strictEqual(v.playbackRate, 2);
}
{ // An advert before the very first video.
  const v = video(), y = start(v);
  y.ad(true); y.tick(); y.tick(); y.ad(false); y.tick();
  assert.strictEqual(v.playbackRate, 1); assert.strictEqual(v.muted, false);
}
console.log('advert script: all passed');
