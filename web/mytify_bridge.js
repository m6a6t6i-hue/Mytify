(() => {
  // bridge.js
  var sessionPromise;
  var progress = { done: 0, total: 0, name: "" };
  var activeJob = null;
  var migrationCancelled = false;
  var pause = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
  async function session() {
    if (!sessionPromise) sessionPromise = fetch("/api/session", { cache: "no-store" }).then(async (response) => {
      if (!response.ok) throw new Error("Nie mo\u017Cna po\u0142\u0105czy\u0107 si\u0119 z katalogiem. Uruchom Mytify.exe.");
      return response.json();
    }).catch((error) => {
      sessionPromise = null;
      throw error;
    });
    return sessionPromise;
  }
  async function api(path, { method = "GET", body, headers = {}, raw = false } = {}) {
    const s = await session();
    const response = await fetch(s.base + path, {
      method,
      cache: "no-store",
      headers: {
        "X-Mytify-Token": s.token,
        ...body !== void 0 && !raw ? { "Content-Type": "application/json" } : {},
        ...headers
      },
      body: body === void 0 ? void 0 : raw ? body : JSON.stringify(body)
    });
    let value;
    try {
      value = await response.json();
    } catch {
      throw new Error("Katalog zwr\xF3ci\u0142 nieprawid\u0142ow\u0105 odpowied\u017A. Otw\xF3rz Mytify ponownie.");
    }
    if (!response.ok) throw new Error(value.error || `B\u0142\u0105d katalogu (${response.status}).`);
    return value;
  }
  async function scan(request) {
    const { job } = await api("/api/scan", { method: "POST", body: request });
    activeJob = job;
    if (migrationCancelled) await api("/api/jobs/" + encodeURIComponent(job), { method: "DELETE" });
    try {
      while (true) {
        const status = await api("/api/jobs/" + encodeURIComponent(job));
        progress = status.progress;
        if (status.finished) {
          if (status.error) throw new Error(status.error);
          return status.result;
        }
        await pause(160);
      }
    } finally {
      activeJob = null;
    }
  }
  async function pick(folder) {
    return (await api("/api/pick", { method: "POST", body: { folder } })).paths;
  }
  function legacyDatabase() {
    return new Promise((resolve) => {
      const request = indexedDB.open("mytify-library");
      request.onupgradeneeded = () => {
        request.transaction.abort();
        resolve(null);
      };
      request.onsuccess = () => {
        const db = request.result;
        if (!db.objectStoreNames.contains("tracks") || !db.objectStoreNames.contains("audio")) {
          db.close();
          resolve(null);
        } else resolve(db);
      };
      request.onerror = () => resolve(null);
    });
  }
  function legacyRead(db, store, id) {
    return new Promise((resolve, reject) => {
      const tx = db.transaction(store, "readonly");
      const request = id === void 0 ? tx.objectStore(store).getAll() : tx.objectStore(store).get(id);
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => reject(request.error);
    });
  }
  async function migrateLegacy() {
    const db = await legacyDatabase();
    if (!db) throw new Error("W tym profilu nie znaleziono biblioteki 0.1. Zamknij Mytify i uruchom MIGRACJA_0.1.cmd, u\u017Cywaj\u0105c tej samej przegl\u0105darki co wcze\u015Bniej.");
    const result = { added: 0, updated: 0, unchanged: 0, duplicates: 0, ignored: 0, missing: 0, offlineSources: 0, errors: [], cancelled: false };
    migrationCancelled = false;
    try {
      const tracks = await legacyRead(db, "tracks");
      for (let i = 0; i < tracks.length; i++) {
        if (migrationCancelled) {
          result.cancelled = true;
          break;
        }
        const track = tracks[i];
        progress = { done: i, total: tracks.length, name: track.fileName || track.title };
        try {
          const audio = await legacyRead(db, "audio", track.id);
          if (!audio?.blob) throw new Error("Brakuje kopii muzyki w starej bibliotece.");
          const report = await api("/api/migrate-v01", {
            method: "POST",
            raw: true,
            body: audio.blob,
            headers: {
              "Content-Type": "application/octet-stream",
              "X-Mytify-Hash": track.id,
              "X-Mytify-Filename": encodeURIComponent(track.fileName),
              "X-Mytify-Liked": String(!!track.liked)
            }
          });
          for (const key of ["added", "updated", "unchanged", "duplicates", "ignored"]) result[key] += report[key] || 0;
          result.errors.push(...report.errors);
        } catch (error) {
          result.errors.push(`${track.fileName}: ${error.message}`);
        }
      }
      progress = { done: tracks.length, total: tracks.length, name: "Przenoszenie zako\u0144czone" };
      return result;
    } finally {
      db.close();
    }
  }
  window.mytifyDropped = (data) => {
    if (window.mytifyOnDrop) window.mytifyOnDrop(JSON.stringify(data));
  };
  window.mytifyBridge = {
    // Desktop window layout (mini player, full screen). Only inside the Mytify window.
    windowAvailable() {
      return !!(window.ipc && window.ipc.postMessage);
    },
    windowAction(body) {
      if (window.ipc && window.ipc.postMessage) window.ipc.postMessage(body);
    },
    async transfer(body) {
      return JSON.stringify(await api("/api/transfer", { method: "POST", body: JSON.parse(body) }));
    },
    async network(action, body) {
      if (action === "protocols") return JSON.stringify((await session()).protocols || []);
      if (action === "settings") return JSON.stringify(await api("/api/sources/" + encodeURIComponent(body) + "/settings"));
      if (action === "downloads") {
        const args = JSON.parse(body);
        if (args.action === "status") return JSON.stringify(await api("/api/downloads"));
        if (!["estimate", "add", "pause", "cancel", "remove", "keep"].includes(args.action)) throw new Error("Nieznana operacja.");
        return JSON.stringify(await api("/api/downloads/" + args.action, { method: "POST", body: args }));
      }
      if (action === "probe") return JSON.stringify(await api("/api/sources/probe", { method: "POST", body: {} }));
      if (action === "played") return JSON.stringify(await api("/api/played/" + encodeURIComponent(body), { method: "POST", body: {} }));
      if (!["test", "browse", "save", "plex-auth"].includes(action)) throw new Error("Nieznana operacja \u017Ar\xF3d\u0142a.");
      return JSON.stringify(await api("/api/sources/" + action, { method: "POST", body: JSON.parse(body) }));
    },
    async ingest(body) {
      const args = JSON.parse(body);
      if (args.action === "logError") {
        try {
          await api("/api/log", { method: "POST", body: { text: String(args.text || "") } });
        } catch (e) {
        }
        return "{}";
      }
      if (args.action === "pickFolder") return JSON.stringify(await api("/api/pick", { method: "POST", body: { folder: true, title: "Wybierz folder na muzyk\u0119" } }));
      return JSON.stringify(await api(args.action === "disc" ? "/api/metadata/disc" : "/api/ingest", { method: "POST", body: args }));
    },
    async audio(route, body) {
      if (!["state", "devices", "command", "levels", "idle"].includes(route)) throw new Error("Nieznana operacja odtwarzania.");
      const token = route === "state" ? JSON.parse(body)?.queueToken : null;
      return JSON.stringify(await api("/api/player/" + route + (token ? "?queueToken=" + encodeURIComponent(token) : ""), route === "command" ? { method: "POST", body: JSON.parse(body) } : {}));
    },
    async metadata(action, argsJson) {
      if (action === 'publishPlex') return JSON.stringify(await api('/api/playlist/plex',{method:'POST',body:JSON.parse(argsJson)}));
      const args = JSON.parse(argsJson);
      if (action === "search") return JSON.stringify(await api("/api/metadata/search?album=" + encodeURIComponent(args.album) + "&artist=" + encodeURIComponent(args.artist)));
      if (action === "release" || action === "cover" || action === "discogs") return JSON.stringify(await api("/api/metadata/" + action + "/" + encodeURIComponent(args)));
      if (action === "edits" || action === "reset") return JSON.stringify(await api("/api/metadata/" + action, { method: "POST", body: args }));
      if (action === "chooseCover") {
        const file = await new Promise((resolve) => {
          const input = document.createElement("input");
          input.type = "file";
          input.accept = "image/png,image/jpeg";
          input.style.display = "none";
          document.body.append(input);
          const finish = (v) => {
            input.remove();
            resolve(v);
          };
          input.onchange = () => finish(input.files?.[0] || null);
          input.oncancel = () => finish(null);
          input.click();
        });
        if (!file) return JSON.stringify({ hash: null, uri: null });
        if (file.size > 8 * 1024 * 1024) throw new Error("Ok\u0142adka jest za du\u017Ca (maks. 8 MB).");
        return JSON.stringify(await api("/api/metadata/cover-file", { method: "POST", body: file, raw: true, headers: { "Content-Type": "application/octet-stream" } }));
      }
      throw new Error("Nieznana operacja metadanych.");
    },
    async artists(action, body) {
      const args = JSON.parse(body || "{}");
      if (action === "photos") return JSON.stringify(await api("/api/artists/photos"));
      if (action === "status") return JSON.stringify(await api("/api/artists/photos/status"));
      if (action === "refresh") return JSON.stringify(await api("/api/artists/photos/refresh", { method: "POST", body: { download: !!args.download, only: args.only || null } }));
      if (action === "cancel") return JSON.stringify(await api("/api/artists/photos/cancel", { method: "POST", body: {} }));
      if (action === "folder") return JSON.stringify(await api("/api/artists/folder"));
      if (action === "setFolder") return JSON.stringify(await api("/api/artists/folder", { method: "POST", body: { path: args.path || null } }));
      if (action === "pick") return JSON.stringify(await api("/api/pick", { method: "POST", body: { folder: true, title: "Wybierz folder ze zdj\u0119ciami wykonawc\xF3w" } }));
      throw new Error("Nieznana operacja.");
    },
    async shop(query, country) {
      return JSON.stringify(await api("/api/shop/search?q=" + encodeURIComponent(query) + "&country=" + encodeURIComponent(country)));
    },
    async radio(action, body) {
      const args = JSON.parse(body || "{}");
      if (action === "search") return JSON.stringify(await api("/api/radio/search?" + new URLSearchParams(Object.entries(args).map(([k, v]) => [k, String(v)])).toString()));
      if (action === "click") return JSON.stringify(await api("/api/radio/click", { method: "POST", body: { id: args.id } }));
      if (action === "probe") return JSON.stringify(await api("/api/radio/probe", { method: "POST", body: { url: args.url } }));
      if (action === "logoBase") {
        const s = await session();
        return JSON.stringify(s.base + "/api/radio/logo?token=" + encodeURIComponent(s.token) + "&u=");
      }
      throw new Error("Nieznana operacja radia.");
    },
    async updateReleases(page) {
      const response = await fetch("https://api.github.com/repos/m6a6t6i-hue/Mytify/releases?per_page=100&page=" + encodeURIComponent(page), {
        cache: "no-store", credentials: "omit", signal: AbortSignal.timeout(8000)
      });
      if (!response.ok) throw new Error("Release check: " + response.status);
      return await response.text();
    },
    async load() {
      return JSON.stringify(await api("/api/library"));
    },
    async loadDelta(revision) {
      return JSON.stringify(await api("/api/library/delta?revision=" + encodeURIComponent(revision)));
    },
    async sources() {
      return JSON.stringify(await api("/api/sources"));
    },
    async search(query) {
      return JSON.stringify(await api("/api/search?q=" + encodeURIComponent(query)));
    },
    async importAudio(folder) {
      migrationCancelled = false;
      progress = { done: 0, total: 0, name: "Wybierz muzyk\u0119" };
      const paths = await pick(folder);
      return JSON.stringify(paths.length && !migrationCancelled ? await scan({ paths, folder }) : { cancelled: true });
    },
    async importPaths(body) {
      migrationCancelled = false;
      const args = JSON.parse(body);
      progress = { done: 0, total: 0, name: "Import" };
      return JSON.stringify(await scan({ paths: args.paths || [], folder: !!args.folder }));
    },
    async rescan(id) {
      migrationCancelled = false;
      return JSON.stringify(await scan({ sourceId: id || "all" }));
    },
    async relink(id) {
      migrationCancelled = false;
      const paths = await pick(true);
      if (!paths.length) return JSON.stringify({ cancelled: true });
      await api("/api/relink", { method: "POST", body: { id, path: paths[0] } });
      return JSON.stringify(await scan({ sourceId: id }));
    },
    async forgetSource(id) {
      await api("/api/sources/" + encodeURIComponent(id), { method: "DELETE" });
    },
    async cancel() {
      migrationCancelled = true;
      if (activeJob) await api("/api/jobs/" + encodeURIComponent(activeJob), { method: "DELETE" });
    },
    async migrate() {
      return JSON.stringify(await migrateLegacy());
    },
    progress() {
      return JSON.stringify(progress);
    },
    async like(id, liked) {
      await api("/api/like/" + encodeURIComponent(id), { method: "POST", body: { liked } });
    },
    async remove(id) {
      await api("/api/tracks/" + encodeURIComponent(id), { method: "DELETE" });
    },
    async playableUri(id) {
      const s = await session();
      return s.base + "/api/audio/" + encodeURIComponent(id) + "?token=" + encodeURIComponent(s.token);
    }
  };
})();
