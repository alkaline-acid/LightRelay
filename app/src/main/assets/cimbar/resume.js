/* Local fountain-frame journal for LightRelay's bundled AirScan page. */
(function () {
  'use strict';
  var database = new Promise(function (resolve, reject) {
    var request = indexedDB.open('lightrelay-cimbar', 1);
    request.onupgradeneeded = function () {
      request.result.createObjectStore('frames', { keyPath: 'key' });
    };
    request.onsuccess = function () { resolve(request.result); };
    request.onerror = function () { reject(request.error); };
  });
  database.catch(function () {});
  var session = null, bytes = 0, stopped = false, seen = new Set();
  var pending = Promise.resolve();
  var LIMIT = 40 * 1024 * 1024;

  function identity(mode, buffer) {
    return [mode, buffer[0], buffer[1], buffer[2], buffer[3]].join(':');
  }
  function frameKey(frame) {
    var hash = 2166136261;
    for (var i = 0; i < frame.length; i++) hash = Math.imul(hash ^ frame[i], 16777619);
    return frame.length + ':' + (hash >>> 0);
  }
  function write(action) {
    pending = pending.catch(function () {}).then(function () {
      return database.then(function (db) {
        return new Promise(function (resolve, reject) {
          var tx = db.transaction('frames', 'readwrite');
          tx.oncomplete = resolve;
          tx.onabort = function () { reject(tx.error); };
          action(tx.objectStore('frames'));
        });
      });
    });
    return pending;
  }

  window.lightRelayJournal = {
    accepts: function (mode, frame) {
      return frame.length >= 6 && (!session || identity(mode, frame) === session);
    },
    add: function (mode, frame) {
      if (frame.length < 6 || stopped || bytes + frame.length > LIMIT) return;
      var id = identity(mode, frame);
      if (session && session !== id) return;
      if (!session) session = id;
      var key = frameKey(frame);
      if (seen.has(key)) return;
      seen.add(key);
      bytes += frame.length;
      var copy = frame.slice();
      write(function (store) { store.put({ key: key, id: id, mode: mode, data: copy }); })
        .catch(function () { stopped = true; });
    },
    load: function () {
      return pending.catch(function () {}).then(function () { return database; }).then(function (db) {
        return new Promise(function (resolve, reject) {
          var req = db.transaction('frames').objectStore('frames').getAll();
          req.onsuccess = function () {
            var frames = req.result;
            if (!frames.length) { resolve([]); return; }
            session = frames[0].id;
            frames = frames.filter(function (frame) { return frame.id === session; });
            bytes = 0;
            for (var frame of frames) { seen.add(frame.key); bytes += frame.data.length; }
            resolve(frames);
          };
          req.onerror = function () { reject(req.error); };
        });
      }).catch(function () { return []; });
    },
    clear: function () {
      session = null;
      bytes = 0;
      stopped = false;
      seen.clear();
      return write(function (store) { store.clear(); }).catch(function () {});
    }
  };
})();
