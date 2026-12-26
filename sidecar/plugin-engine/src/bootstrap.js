// Gamanga V2 Plugin Runtime Bootstrap (Venera Superset)
(function (global) {
  "use strict";

  const __pendingEffects = Object.create(null);
  const __callResults = Object.create(null);
  const __logs = [];
  const MAX_LOGS = 128;
  let __activeCallId = 0;
  let __kvCache = Object.create(null);
  let __kvOps = [];
  let __cookieOps = [];
  let __uiMessages = [];
  const __dialogCallbacks = Object.create(null);
  let __dialogSeq = 0;
  let __nextTimerId = 1;
  const __cancelledTimers = Object.create(null);

  global.__gamanga_reset_state = function () {
    for (const k in __pendingEffects) delete __pendingEffects[k];
    for (const k in __callResults) delete __callResults[k];
    for (const k in __cancelledTimers) delete __cancelledTimers[k];
    for (const k in __timerEffectIds) delete __timerEffectIds[k];
    for (const k in __dialogCallbacks) delete __dialogCallbacks[k];
    __imageCallbacks.clear();
    __logs.length = 0;
    __uiMessages.length = 0;
    __cookieOps.length = 0;
    __kvCache = Object.create(null);
    __kvOps = [];
    __activeCallId = 0;
    global.__gamangaActiveSource = null;
    global.__gamanga_img_resp_state = { done: false, ok: false, value: null, error: null };
  };

  global.__gamanga_abort_call = function (callId, reason) {
    const msg = String(reason || "Plugin call aborted");
    if (callId) {
      delete __callResults[callId];
    } else {
      for (const k in __callResults) delete __callResults[k];
    }
    for (const k in __pendingEffects) {
      const entry = __pendingEffects[k];
      if (!callId || (entry && entry.callId === callId)) {
        delete __pendingEffects[k];
        try {
          if (entry && typeof entry.reject === "function") {
            entry.reject(new Error(msg));
          }
        } catch (_) {}
      }
    }
  };

  function __pushLog(level, args) {
    if (__logs.length >= MAX_LOGS) __logs.shift();
    const text = Array.prototype.map
      .call(args, function (x) {
        if (typeof x === "string") return x;
        try {
          return JSON.stringify(x);
        } catch (_) {
          return String(x);
        }
      })
      .join(" ");
    __logs.push({ level: level, message: text });
  }

  global.console = {
    log: function () { __pushLog("info", arguments); },
    info: function () { __pushLog("info", arguments); },
    warn: function () { __pushLog("warn", arguments); },
    error: function () { __pushLog("error", arguments); },
    debug: function () { __pushLog("debug", arguments); },
  };

  function __toBytesInput(val) {
    if (typeof val === "string" || val instanceof Uint8Array || val instanceof ArrayBuffer) {
      return val;
    }
    if (ArrayBuffer.isView(val)) {
      return new Uint8Array(val.buffer, val.byteOffset, val.byteLength);
    }
    if (Array.isArray(val)) {
      return new Uint8Array(val);
    }
    return String(val == null ? "" : val);
  }

  function __hostEffect(kind, payload) {
    return new Promise(function (resolve, reject) {
      const effectId = __native_enqueue_effect(kind, JSON.stringify(payload || {}));
      __pendingEffects[effectId] = {
        callId: __activeCallId,
        resolve: resolve,
        reject: reject,
      };
    });
  }

  global.__gamanga_resume_effect_bytes = function (effectId, status, url, headersJson, arrayBuffer) {
    const entry = __pendingEffects[effectId];
    if (!entry) return false;
    delete __pendingEffects[effectId];
    const prevCallId = __activeCallId;
    if (!__activeCallId && entry.callId) {
      __activeCallId = entry.callId;
    }
    let headers = {};
    if (headersJson && headersJson.length > 0) {
      try {
        headers = JSON.parse(headersJson) || {};
      } catch (_) {
        headers = {};
      }
    }
    try {
      entry.resolve({
        status: Number(status || 0),
        url: String(url || ""),
        headers: headers,
        body: arrayBuffer instanceof ArrayBuffer ? arrayBuffer : new ArrayBuffer(0),
        __rawBytes: true,
      });
    } finally {
      __activeCallId = prevCallId;
    }
    return true;
  };

  global.__gamanga_resume_effect = function (effectId, ok, payloadJson) {
    const entry = __pendingEffects[effectId];
    if (!entry) return false;
    delete __pendingEffects[effectId];
    const prevCallId = __activeCallId;
    if (!__activeCallId && entry.callId) {
      __activeCallId = entry.callId;
    }
    let parsed = null;
    if (payloadJson && payloadJson.length > 0) {
      try {
        parsed = JSON.parse(payloadJson);
      } catch (_) {
        parsed = payloadJson;
      }
    }
    try {
      if (ok) {
        entry.resolve(parsed);
      } else {
        const msg =
          parsed && typeof parsed === "object" && parsed.error
            ? String(parsed.error)
            : String(parsed || "Host effect failed");
        entry.reject(new Error(msg));
      }
    } finally {
      __activeCallId = prevCallId;
    }
    return true;
  };

  global.Convert = {
    encodeUtf8: function (str) {
      return __native_utf8_encode(String(str == null ? "" : str));
    },
    decodeUtf8: function (bytes) {
      return __native_utf8_decode(__toBytesInput(bytes));
    },
    encodeGbk: function (str) {
      return __native_gbk_encode(String(str == null ? "" : str));
    },
    decodeGbk: function (bytes) {
      return __native_gbk_decode(__toBytesInput(bytes));
    },
    encodeBase64: function (val) {
      return __native_b64_encode(__toBytesInput(val));
    },
    decodeBase64: function (str) {
      return __native_b64_decode(String(str == null ? "" : str));
    },
    hexEncode: function (val) {
      return __native_hex_encode(__toBytesInput(val));
    },
    hexDecode: function (str) {
      return __native_hex_decode(String(str == null ? "" : str));
    },
    // CONSTRAINT: Venera Convert hash APIs return raw digest bytes; callers use Convert.hexEncode() for hex text.
    md5: function (val) {
      return __native_hash_bytes("md5", __toBytesInput(val));
    },
    sha1: function (val) {
      return __native_hash_bytes("sha1", __toBytesInput(val));
    },
    sha256: function (val) {
      return __native_hash_bytes("sha256", __toBytesInput(val));
    },
    sha512: function (val) {
      return __native_hash_bytes("sha512", __toBytesInput(val));
    },
    hmac: function (key, data, hash) {
      return __native_hmac_bytes(
        String(hash || "sha256"),
        __toBytesInput(key),
        __toBytesInput(data)
      );
    },
    hmacString: function (key, data, hash) {
      return __native_hmac_hex(
        String(hash || "sha256"),
        __toBytesInput(key),
        __toBytesInput(data)
      );
    },
    decryptAesEcb: function (value, key, padding) {
      return padding == null
        ? __native_aes_ecb_decrypt(__toBytesInput(value), __toBytesInput(key))
        : __native_aes_ecb_decrypt(__toBytesInput(value), __toBytesInput(key), String(padding));
    },
    encryptAesEcb: function (value, key, padding) {
      return padding == null
        ? __native_aes_ecb_encrypt(__toBytesInput(value), __toBytesInput(key))
        : __native_aes_ecb_encrypt(__toBytesInput(value), __toBytesInput(key), String(padding));
    },
    decryptAesCbc: function (value, key, iv, padding) {
      return padding == null
        ? __native_aes_cbc_decrypt(__toBytesInput(value), __toBytesInput(key), __toBytesInput(iv))
        : __native_aes_cbc_decrypt(__toBytesInput(value), __toBytesInput(key), __toBytesInput(iv), String(padding));
    },
    encryptAesCbc: function (value, key, iv, padding) {
      return padding == null
        ? __native_aes_cbc_encrypt(__toBytesInput(value), __toBytesInput(key), __toBytesInput(iv))
        : __native_aes_cbc_encrypt(__toBytesInput(value), __toBytesInput(key), __toBytesInput(iv), String(padding));
    },
    decryptAesCfb: function (value, key, iv) {
      return __native_aes_cfb_decrypt(
        __toBytesInput(value),
        __toBytesInput(key),
        __toBytesInput(iv)
      );
    },
    encryptAesCfb: function (value, key, iv) {
      return __native_aes_cfb_encrypt(
        __toBytesInput(value),
        __toBytesInput(key),
        __toBytesInput(iv)
      );
    },
    decryptAesOfb: function (value, key, iv) {
      return __native_aes_ofb_crypt(
        __toBytesInput(value),
        __toBytesInput(key),
        __toBytesInput(iv)
      );
    },
    encryptAesOfb: function (value, key, iv) {
      return __native_aes_ofb_crypt(
        __toBytesInput(value),
        __toBytesInput(key),
        __toBytesInput(iv)
      );
    },
    decryptRsa: function (value, key) {
      return __native_rsa_decrypt(__toBytesInput(value), __toBytesInput(key));
    },
    gzipCompress: function (val) {
      return __native_gzip_compress(__toBytesInput(val));
    },
    gzipDecompress: function (val) {
      return __native_gzip_decompress(__toBytesInput(val));
    },
  };

  function __escapeCssIdent(ident) {
    const s = String(ident);
    let out = "";
    for (let i = 0; i < s.length; i++) {
      const code = s.charCodeAt(i);
      if (code === 0x00) {
        out += "\uFFFD";
      } else if (
        (code >= 0x01 && code <= 0x1f) ||
        code === 0x7f ||
        (i === 0 && code >= 0x30 && code <= 0x39) ||
        (i === 1 && code >= 0x30 && code <= 0x39 && s.charCodeAt(0) === 0x2d)
      ) {
        out += "\\" + code.toString(16) + " ";
      } else if (
        code >= 0x80 ||
        code === 0x2d ||
        code === 0x5f ||
        (code >= 0x30 && code <= 0x39) ||
        (code >= 0x41 && code <= 0x5a) ||
        (code >= 0x61 && code <= 0x7a)
      ) {
        out += s.charAt(i);
      } else {
        out += "\\" + s.charAt(i);
      }
    }
    return out;
  }

  class HtmlNode {
    constructor(docId, nodeType, text, elementIdx) {
      this._docId = docId;
      this._type = String(nodeType || "other");
      this._text = String(text == null ? "" : text);
      this._elementIdx = typeof elementIdx === "number" ? elementIdx : -1;
    }
    get type() {
      return this._type;
    }
    get text() {
      if (this._elementIdx >= 0) {
        return __native_html_text(this._docId, this._elementIdx);
      }
      return this._text;
    }
    toElement() {
      return this._elementIdx < 0 ? null : new HtmlElement(this._docId, this._elementIdx);
    }
  }

  class HtmlElement {
    constructor(docId, nodeIdx) {
      this._docId = docId;
      this._nodeIdx = nodeIdx;
    }
    get text() {
      return __native_html_text(this._docId, this._nodeIdx);
    }
    get innerHTML() {
      return __native_html_inner_html(this._docId, this._nodeIdx);
    }
    get innerHtml() {
      return this.innerHTML;
    }
    get html() {
      return __native_html_outer_html(this._docId, this._nodeIdx);
    }
    get outerHtml() {
      return this.html;
    }
    get outerHTML() {
      return this.html;
    }
    get id() {
      return this.attr("id") || "";
    }
    get localName() {
      return __native_html_local_name(this._docId, this._nodeIdx);
    }
    get classNames() {
      const cls = this.attr("class");
      if (!cls) return [];
      return String(cls).trim().split(/\s+/).filter(Boolean);
    }
    get attributes() {
      return __native_html_attributes(this._docId, this._nodeIdx);
    }
    attr(name) {
      return __native_html_attr(this._docId, this._nodeIdx, String(name));
    }
    querySelector(css) {
      const idx = __native_html_query_selector(this._docId, this._nodeIdx, String(css));
      return idx < 0 ? null : new HtmlElement(this._docId, idx);
    }
    querySelectorAll(css) {
      const arr = __native_html_query_selector_all(this._docId, this._nodeIdx, String(css));
      const docId = this._docId;
      return arr.map(function (i) { return new HtmlElement(docId, i); });
    }
    getElementById(id) {
      if (id == null) return null;
      const trimmed = String(id).trim();
      if (!trimmed) return null;
      return this.querySelector("#" + __escapeCssIdent(trimmed));
    }
    getElementsByClassName(cls) {
      if (cls == null) return [];
      const parts = String(cls).trim().split(/\s+/).filter(Boolean);
      if (parts.length === 0) return [];
      return this.querySelectorAll("." + parts.map(__escapeCssIdent).join("."));
    }
    getElementsByTagName(tag) {
      if (tag == null) return [];
      const trimmed = String(tag).trim();
      if (!trimmed) return [];
      return this.querySelectorAll(trimmed);
    }
    get children() {
      const arr = __native_html_children(this._docId, this._nodeIdx);
      const docId = this._docId;
      return arr.map(function (i) { return new HtmlElement(docId, i); });
    }
    get nodes() {
      const list = __native_html_nodes(this._docId, this._nodeIdx);
      const docId = this._docId;
      return list.map(function (n) {
        return new HtmlNode(docId, n.node_type, n.text, n.element_idx);
      });
    }
    get parent() {
      const idx = __native_html_parent(this._docId, this._nodeIdx);
      return idx < 0 ? null : new HtmlElement(this._docId, idx);
    }
    get previousElementSibling() {
      const idx = __native_html_sibling(this._docId, this._nodeIdx, false);
      return idx < 0 ? null : new HtmlElement(this._docId, idx);
    }
    get previousSibling() {
      return this.previousElementSibling;
    }
    get nextElementSibling() {
      const idx = __native_html_sibling(this._docId, this._nodeIdx, true);
      return idx < 0 ? null : new HtmlElement(this._docId, idx);
    }
    get nextSibling() {
      return this.nextElementSibling;
    }
  }

  class HtmlDocument {
    constructor(html) {
      this._docId = __native_html_parse(String(html == null ? "" : html));
    }
    querySelector(css) {
      const idx = __native_html_query_selector(this._docId, -1, String(css));
      return idx < 0 ? null : new HtmlElement(this._docId, idx);
    }
    querySelectorAll(css) {
      const arr = __native_html_query_selector_all(this._docId, -1, String(css));
      const docId = this._docId;
      return arr.map(function (i) { return new HtmlElement(docId, i); });
    }
    getElementById(id) {
      if (id == null) return null;
      const trimmed = String(id).trim();
      if (!trimmed) return null;
      return this.querySelector("#" + __escapeCssIdent(trimmed));
    }
    getElementsByClassName(cls) {
      if (cls == null) return [];
      const parts = String(cls).trim().split(/\s+/).filter(Boolean);
      if (parts.length === 0) return [];
      return this.querySelectorAll("." + parts.map(__escapeCssIdent).join("."));
    }
    getElementsByTagName(tag) {
      if (tag == null) return [];
      const trimmed = String(tag).trim();
      if (!trimmed) return [];
      return this.querySelectorAll(trimmed);
    }
    dispose() {
      if (this._docId > 0) {
        __native_html_dispose(this._docId);
        this._docId = 0;
      }
    }
  }

  global.HtmlDocument = HtmlDocument;
  global.HtmlElement = HtmlElement;
  global.HtmlNode = HtmlNode;

  global.compute = function (fnOrCode) {
    const args = Array.prototype.slice.call(arguments, 1);
    return Promise.resolve().then(function () {
      if (typeof fnOrCode === "function") {
        return fnOrCode.apply(null, args);
      }
      if (typeof fnOrCode === "string") {
        const compiled = new Function("return (" + fnOrCode + ")");
        const fn = compiled();
        if (typeof fn === "function") {
          return fn.apply(null, args);
        }
        return fn;
      }
      throw new TypeError("compute() expects a function or code string");
    });
  };

  global.btoa = function (str) {
    const s = String(str == null ? "" : str);
    const bytes = new Uint8Array(s.length);
    for (let i = 0; i < s.length; i++) {
      const code = s.charCodeAt(i);
      if (code > 0xff) {
        throw new Error("btoa: character out of Latin1 range");
      }
      bytes[i] = code;
    }
    return __native_b64_encode(bytes);
  };

  global.atob = function (b64) {
    const cleaned = String(b64 == null ? "" : b64).replace(/[\t\n\f\r ]+/g, "");
    const bytes = new Uint8Array(__native_b64_decode(cleaned));
    let out = "";
    for (let i = 0; i < bytes.length; i++) {
      out += String.fromCharCode(bytes[i]);
    }
    return out;
  };

  global.APP = {
    version: "1.6.3",
    locale: "zh_CN",
    platform: "windows",
  };

  global.randomInt = function (min, max) {
    const lo = Math.ceil(Number(min));
    const hi = Math.floor(Number(max));
    if (!Number.isFinite(lo) || !Number.isFinite(hi)) return 0;
    if (hi <= lo) return lo;
    return Math.floor(Math.random() * (hi - lo + 1)) + lo;
  };

  global.randomDouble = function (min, max) {
    const lo = Number(min);
    const hi = Number(max);
    if (!Number.isFinite(lo) || !Number.isFinite(hi)) return 0;
    return Math.random() * (hi - lo) + lo;
  };

  global.createUuid = function () {
    const hex = "0123456789abcdef";
    let out = "";
    for (let i = 0; i < 36; i++) {
      if (i === 8 || i === 13 || i === 18 || i === 23) {
        out += "-";
      } else if (i === 14) {
        out += "4";
      } else if (i === 19) {
        out += hex[(Math.random() * 4 | 0) + 8];
      } else {
        out += hex[Math.random() * 16 | 0];
      }
    }
    return out;
  };

  global.TextEncoder = class TextEncoder {
    encode(str) {
      return new Uint8Array(__native_utf8_encode(String(str == null ? "" : str)));
    }
  };

  global.TextDecoder = class TextDecoder {
    decode(bytes) {
      return __native_utf8_decode(__toBytesInput(bytes));
    }
  };

  function __recordUiMessage(msg) {
    const text = String(msg == null ? "" : msg).trim();
    if (!text) return;
    if (__uiMessages.length >= 32) __uiMessages.shift();
    __uiMessages.push(text.slice(0, 500));
    __pushLog("info", [text]);
  }

  global.UI = {
    showMessage: function (message) {
      __recordUiMessage(message);
    },
    showDialog: function (title, content, actions) {
      const t = String(title == null ? "" : title);
      const c = String(content == null ? "" : content);
      const normalizedActions = [];
      if (Array.isArray(actions)) {
        for (let i = 0; i < actions.length && normalizedActions.length < 6; i++) {
          const a = actions[i];
          if (!a || typeof a !== "object") continue;
          const id = "dlg_" + (++__dialogSeq);
          if (typeof a.callback === "function") {
            __dialogCallbacks[id] = a.callback;
          }
          normalizedActions.push({
            id: id,
            title: String(a.title || a.label || ("操作 " + (i + 1))),
            style: String(a.style || "text"),
          });
        }
      }
      __recordUiMessage(t ? (c ? t + "：" + c : t) : c);
      return Promise.resolve({ title: t, content: c, actions: normalizedActions });
    },
    launchUrl: function (url) {
      __pushLog("info", ["launchUrl:" + String(url || "")]);
    },
    showLoading: function () {
      return { dismiss: function () {} };
    },
    cancelLoading: function () {},
    showInputDialog: function () {
      return Promise.resolve(null);
    },
    showSelectDialog: function () {
      return Promise.resolve(null);
    },
  };

  if (typeof global.sendMessage !== "function") {
    global.sendMessage = function (message) {
      if (typeof message === "string") {
        __recordUiMessage(message);
      } else if (message && typeof message === "object" && message.message != null) {
        __recordUiMessage(message.message);
      }
      return null;
    };
  }

  const __timerEffectIds = Object.create(null);

  global.setTimeout = function (fn, delayMs) {
    const id = __nextTimerId++;
    const ms = Math.max(0, Math.min(10000, Number(delayMs) || 0));
    const extraArgs = Array.prototype.slice.call(arguments, 2);
    const effectId = __native_enqueue_effect("sleep", JSON.stringify({ ms: ms }));
    __timerEffectIds[id] = effectId;
    new Promise(function (resolve, reject) {
      __pendingEffects[effectId] = {
        callId: __activeCallId,
        resolve: resolve,
        reject: reject,
      };
    }).then(
      function () {
        const cancelled = !!__cancelledTimers[id];
        delete __cancelledTimers[id];
        delete __timerEffectIds[id];
        if (cancelled || typeof fn !== "function") {
          return;
        }
        try {
          fn.apply(null, extraArgs);
        } catch (err) {
          __pushLog("error", [__formatError(err)]);
        }
      },
      function () {
        delete __cancelledTimers[id];
        delete __timerEffectIds[id];
      }
    );
    return id;
  };

  global.clearTimeout = function (id) {
    if (id == null) return;
    __cancelledTimers[id] = true;
    const effectId = __timerEffectIds[id];
    if (effectId != null) {
      delete __timerEffectIds[id];
      if (typeof __native_cancel_effect === "function" && __native_cancel_effect(effectId)) {
        delete __pendingEffects[effectId];
      }
    }
  };

  class Cookie {
    constructor(obj) {
      Object.assign(this, obj || {});
    }
  }
  global.Cookie = Cookie;

  class Headers {
    constructor(init) {
      this._map = Object.create(null);
      if (!init) return;
      if (init instanceof Headers) {
        init.forEach((v, k) => this.append(k, v));
      } else if (Array.isArray(init)) {
        for (let i = 0; i < init.length; i++) {
          const pair = init[i];
          if (Array.isArray(pair) && pair.length >= 2) {
            this.append(pair[0], pair[1]);
          }
        }
      } else if (typeof init === "object") {
        const keys = Object.keys(init);
        for (let i = 0; i < keys.length; i++) {
          this.set(keys[i], init[keys[i]]);
        }
      }
    }
    append(name, value) {
      const k = String(name).toLowerCase();
      const v = String(value);
      this._map[k] = Object.prototype.hasOwnProperty.call(this._map, k)
        ? this._map[k] + ", " + v
        : v;
    }
    set(name, value) {
      this._map[String(name).toLowerCase()] = String(value);
    }
    get(name) {
      const k = String(name).toLowerCase();
      return Object.prototype.hasOwnProperty.call(this._map, k) ? this._map[k] : null;
    }
    has(name) {
      return Object.prototype.hasOwnProperty.call(this._map, String(name).toLowerCase());
    }
    delete(name) {
      delete this._map[String(name).toLowerCase()];
    }
    entries() {
      return Object.keys(this._map).map((k) => [k, this._map[k]]);
    }
    keys() {
      return Object.keys(this._map);
    }
    values() {
      return Object.keys(this._map).map((k) => this._map[k]);
    }
    forEach(cb, thisArg) {
      const keys = Object.keys(this._map);
      for (let i = 0; i < keys.length; i++) {
        cb.call(thisArg, this._map[keys[i]], keys[i], this);
      }
    }
    toPlainObject() {
      return Object.assign({}, this._map);
    }
    [Symbol.iterator]() {
      return this.entries()[Symbol.iterator]();
    }
  }
  global.Headers = Headers;

  function __safeDecodeParam(s) {
    const replaced = s.replace(/\+/g, " ");
    try {
      return decodeURIComponent(replaced);
    } catch (_) {
      return replaced;
    }
  }

  class URLSearchParams {
    constructor(init) {
      this._entries = [];
      if (!init) return;
      if (typeof init === "string") {
        const s = init.charAt(0) === "?" ? init.slice(1) : init;
        if (!s) return;
        const parts = s.split("&");
        for (let i = 0; i < parts.length; i++) {
          if (!parts[i]) continue;
          const eq = parts[i].indexOf("=");
          const rawK = eq >= 0 ? parts[i].slice(0, eq) : parts[i];
          const rawV = eq >= 0 ? parts[i].slice(eq + 1) : "";
          this._entries.push([
            __safeDecodeParam(rawK),
            __safeDecodeParam(rawV),
          ]);
        }
      } else if (init instanceof URLSearchParams) {
        this._entries = init._entries.map((p) => [p[0], p[1]]);
      } else if (Array.isArray(init)) {
        for (let i = 0; i < init.length; i++) {
          if (Array.isArray(init[i]) && init[i].length >= 2) {
            this._entries.push([String(init[i][0]), String(init[i][1])]);
          }
        }
      } else if (typeof init === "object") {
        const keys = Object.keys(init);
        for (let i = 0; i < keys.length; i++) {
          this._entries.push([keys[i], String(init[keys[i]])]);
        }
      }
    }
    append(name, value) {
      this._entries.push([String(name), String(value)]);
    }
    set(name, value) {
      const k = String(name);
      const v = String(value);
      let replaced = false;
      const next = [];
      for (let i = 0; i < this._entries.length; i++) {
        if (this._entries[i][0] === k) {
          if (!replaced) {
            next.push([k, v]);
            replaced = true;
          }
        } else {
          next.push(this._entries[i]);
        }
      }
      if (!replaced) next.push([k, v]);
      this._entries = next;
    }
    get(name) {
      const k = String(name);
      for (let i = 0; i < this._entries.length; i++) {
        if (this._entries[i][0] === k) return this._entries[i][1];
      }
      return null;
    }
    getAll(name) {
      const k = String(name);
      const out = [];
      for (let i = 0; i < this._entries.length; i++) {
        if (this._entries[i][0] === k) out.push(this._entries[i][1]);
      }
      return out;
    }
    has(name) {
      return this.get(name) !== null;
    }
    delete(name) {
      const k = String(name);
      this._entries = this._entries.filter((p) => p[0] !== k);
    }
    entries() {
      return this._entries.slice();
    }
    keys() {
      return this._entries.map((p) => p[0]);
    }
    values() {
      return this._entries.map((p) => p[1]);
    }
    forEach(cb, thisArg) {
      for (let i = 0; i < this._entries.length; i++) {
        cb.call(thisArg, this._entries[i][1], this._entries[i][0], this);
      }
    }
    toString() {
      return this._entries
        .map((p) => encodeURIComponent(p[0]) + "=" + encodeURIComponent(p[1]))
        .join("&");
    }
    [Symbol.iterator]() {
      return this._entries.slice()[Symbol.iterator]();
    }
  }
  global.URLSearchParams = URLSearchParams;

  function __normalizePath(path) {
    const isAbs = path.charAt(0) === "/";
    const parts = path.split("/");
    const stack = [];
    for (let i = 0; i < parts.length; i++) {
      const seg = parts[i];
      if (seg === "" || seg === ".") {
        continue;
      }
      if (seg === "..") {
        if (stack.length > 0) stack.pop();
      } else {
        stack.push(seg);
      }
    }
    let joined = (isAbs ? "/" : "") + stack.join("/");
    if (path.length > 1 && path.charAt(path.length - 1) === "/" && joined.charAt(joined.length - 1) !== "/") {
      joined += "/";
    }
    return joined || "/";
  }

  function __parseAbsoluteUrl(raw) {
    const m = /^([a-zA-Z][a-zA-Z0-9+.-]*):(\/\/)?([^/?#]*)([^?#]*)(\?[^#]*)?(#.*)?$/.exec(raw);
    if (!m) {
      throw new TypeError("Invalid URL: " + raw);
    }
    const protocol = m[1].toLowerCase() + ":";
    const authority = m[3] || "";
    let username = "";
    let password = "";
    let hostPort = authority;
    const atIdx = authority.lastIndexOf("@");
    if (atIdx >= 0) {
      const userInfo = authority.slice(0, atIdx);
      hostPort = authority.slice(atIdx + 1);
      const colonIdx = userInfo.indexOf(":");
      if (colonIdx >= 0) {
        username = userInfo.slice(0, colonIdx);
        password = userInfo.slice(colonIdx + 1);
      } else {
        username = userInfo;
      }
    }
    let hostname = hostPort;
    let port = "";
    if (hostPort.charAt(0) === "[") {
      const endBracket = hostPort.indexOf("]");
      if (endBracket >= 0) {
        hostname = hostPort.slice(0, endBracket + 1);
        if (hostPort.charAt(endBracket + 1) === ":") {
          port = hostPort.slice(endBracket + 2);
        }
      }
    } else {
      const colonIdx = hostPort.lastIndexOf(":");
      if (colonIdx >= 0) {
        hostname = hostPort.slice(0, colonIdx);
        port = hostPort.slice(colonIdx + 1);
      }
    }
    hostname = hostname.toLowerCase();
    if ((protocol === "http:" && port === "80") || (protocol === "https:" && port === "443")) {
      port = "";
    }
    const pathname = __normalizePath(m[4] || "/");
    const search = m[5] && m[5] !== "?" ? m[5] : "";
    const hash = m[6] && m[6] !== "#" ? m[6] : "";
    return { protocol, username, password, hostname, port, pathname, search, hash };
  }

  class URL {
    constructor(input, base) {
      const raw = String(input == null ? "" : input).trim();
      let resolved = raw;
      if (!/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(raw)) {
        if (base === undefined || base === null) {
          throw new TypeError("Invalid URL: " + raw);
        }
        const b = base instanceof URL ? base : new URL(String(base));
        if (raw.indexOf("//") === 0) {
          resolved = b.protocol + raw;
        } else if (raw.charAt(0) === "/") {
          resolved = b.origin + raw;
        } else if (raw.charAt(0) === "?") {
          resolved = b.origin + b.pathname + raw;
        } else if (raw.charAt(0) === "#") {
          resolved = b.origin + b.pathname + b.search + raw;
        } else if (raw === "") {
          resolved = b.href;
        } else {
          const baseDir = b.pathname.slice(0, b.pathname.lastIndexOf("/") + 1);
          resolved = b.origin + baseDir + raw;
        }
      }
      const p = __parseAbsoluteUrl(resolved);
      this.protocol = p.protocol;
      this.username = p.username;
      this.password = p.password;
      this.hostname = p.hostname;
      this.port = p.port;
      this.pathname = p.pathname;
      this.hash = p.hash;
      this._searchParams = new URLSearchParams(p.search);
    }
    get host() {
      return this.port ? this.hostname + ":" + this.port : this.hostname;
    }
    set host(val) {
      const s = String(val == null ? "" : val).trim();
      let nextHost = "";
      let nextPort = "";
      if (s.charAt(0) === "[") {
        const closeBracket = s.indexOf("]");
        if (closeBracket >= 0) {
          nextHost = s.slice(0, closeBracket + 1).toLowerCase();
          if (s.charAt(closeBracket + 1) === ":") {
            nextPort = s.slice(closeBracket + 2);
          }
        } else {
          nextHost = s.toLowerCase();
        }
      } else {
        const colonIdx = s.lastIndexOf(":");
        if (colonIdx >= 0) {
          nextHost = s.slice(0, colonIdx).toLowerCase();
          nextPort = s.slice(colonIdx + 1);
        } else {
          nextHost = s.toLowerCase();
        }
      }
      if ((this.protocol === "http:" && nextPort === "80") || (this.protocol === "https:" && nextPort === "443")) {
        nextPort = "";
      }
      this.hostname = nextHost;
      this.port = nextPort;
    }
    get origin() {
      return this.protocol + "//" + this.host;
    }
    get search() {
      const q = this._searchParams.toString();
      return q ? "?" + q : "";
    }
    set search(val) {
      this._searchParams = new URLSearchParams(String(val == null ? "" : val));
    }
    get searchParams() {
      return this._searchParams;
    }
    get href() {
      let auth = "";
      if (this.username) {
        auth = this.password ? this.username + ":" + this.password + "@" : this.username + "@";
      }
      return this.protocol + "//" + auth + this.host + this.pathname + this.search + this.hash;
    }
    set href(val) {
      const next = new URL(String(val));
      this.protocol = next.protocol;
      this.username = next.username;
      this.password = next.password;
      this.hostname = next.hostname;
      this.port = next.port;
      this.pathname = next.pathname;
      this.hash = next.hash;
      this._searchParams = next._searchParams;
    }
    toString() {
      return this.href;
    }
    toJSON() {
      return this.href;
    }
  }
  global.URL = URL;

  global.fetch = function (input, init) {
    const opts = init && typeof init === "object" ? init : {};
    const url =
      typeof input === "string"
        ? input
        : input && typeof input === "object" && input.url
          ? String(input.url)
          : String(input || "");
    const method = String(
      opts.method || (input && typeof input === "object" && input.method) || "GET"
    ).toUpperCase();
    const rawHeaders =
      opts.headers !== undefined
        ? opts.headers
        : input && typeof input === "object"
          ? input.headers
          : undefined;
    const headersObj = new Headers(rawHeaders).toPlainObject();
    let body =
      opts.body !== undefined
        ? opts.body
        : input && typeof input === "object"
          ? input.body
          : null;
    if (body instanceof URLSearchParams) {
      body = body.toString();
      if (!headersObj["content-type"]) {
        headersObj["content-type"] = "application/x-www-form-urlencoded;charset=UTF-8";
      }
    }
    return global.Network.fetchBytes(method, url, headersObj, body).then(function (resp) {
      const status = Number(resp && resp.status ? resp.status : 0);
      let rawBuf;
      if (resp && resp.body instanceof ArrayBuffer) {
        rawBuf = resp.body;
      } else if (resp && ArrayBuffer.isView(resp.body)) {
        rawBuf = resp.body.buffer.slice(resp.body.byteOffset, resp.body.byteOffset + resp.body.byteLength);
      } else {
        rawBuf = new ArrayBuffer(0);
      }
      const rawHeaders = resp && resp.headers ? resp.headers : {};
      const respUrl = resp && resp.url ? String(resp.url) : url;
      let decodedText = null;
      const getText = function () {
        if (decodedText === null) {
          decodedText = __native_utf8_decode(new Uint8Array(rawBuf));
        }
        return decodedText;
      };
      const makeResponse = function () {
        return {
          ok: status >= 200 && status < 300,
          status: status,
          statusText: "",
          url: respUrl,
          headers: new Headers(rawHeaders),
          text: function () {
            return Promise.resolve(getText());
          },
          json: function () {
            return Promise.resolve().then(function () {
              return JSON.parse(getText());
            });
          },
          bytes: function () {
            return Promise.resolve(new Uint8Array(rawBuf.slice(0)));
          },
          arrayBuffer: function () {
            return Promise.resolve(rawBuf.slice(0));
          },
          clone: function () {
            return makeResponse();
          },
        };
      };
      return makeResponse();
    });
  };

  function __encodeRequestBody(data) {
    if (data == null) {
      return { body: null, bodyIsBase64: false };
    }
    if (data instanceof ArrayBuffer || ArrayBuffer.isView(data)) {
      return { body: __native_b64_encode(__toBytesInput(data)), bodyIsBase64: true };
    }
    return {
      body: typeof data === "string" ? data : JSON.stringify(data),
      bodyIsBase64: false,
    };
  }

  global.Network = {
    sendRequest: function (method, url, headers, data) {
      const encoded = __encodeRequestBody(data);
      return __hostEffect("http", {
        method: String(method || "GET").toUpperCase(),
        url: String(url || ""),
        headers: headers || {},
        body: encoded.body,
        bodyIsBase64: encoded.bodyIsBase64,
      });
    },
    fetchBytes: function (method, url, headers, data) {
      const encoded = __encodeRequestBody(data);
      return __hostEffect("http", {
        method: String(method || "GET").toUpperCase(),
        url: String(url || ""),
        headers: headers || {},
        body: encoded.body,
        bodyIsBase64: encoded.bodyIsBase64,
        responseType: "bytes",
      }).then(function (resp) {
        let ab;
        if (resp && resp.__rawBytes && resp.body instanceof ArrayBuffer) {
          ab = resp.body;
        } else if (resp && typeof resp.bodyBase64 === "string") {
          ab = __native_b64_decode(resp.bodyBase64);
        } else {
          ab = __native_utf8_encode(resp && resp.body != null ? String(resp.body) : "");
        }
        return {
          status: Number(resp && resp.status ? resp.status : 0),
          headers: (resp && resp.headers) || {},
          body: ab,
          url: resp && resp.url ? String(resp.url) : String(url || ""),
        };
      });
    },
    get: function (url, headers) {
      return global.Network.sendRequest("GET", url, headers, null);
    },
    post: function (url, headers, data) {
      return global.Network.sendRequest("POST", url, headers, data);
    },
    put: function (url, headers, data) {
      return global.Network.sendRequest("PUT", url, headers, data);
    },
    patch: function (url, headers, data) {
      return global.Network.sendRequest("PATCH", url, headers, data);
    },
    delete: function (url, headers, data) {
      return global.Network.sendRequest("DELETE", url, headers, data == null ? null : data);
    },
    fetch: function (url, options) {
      return global.fetch(url, options);
    },
    setCookies: function (url, cookies) {
      const targetUrl = String(url || "");
      const list = Array.isArray(cookies) ? cookies : [];
      return __hostEffect("cookie", { op: "set", url: targetUrl, cookies: list });
    },
    getCookies: function (url) {
      return __hostEffect("cookie", { op: "get", url: String(url || "") });
    },
    deleteCookies: function (url) {
      const targetUrl = String(url || "");
      return __hostEffect("cookie", { op: "delete", url: targetUrl });
    },
  };

  global.Browser = {
    open: function (url, options) {
      return __hostEffect("browser", { action: "open", url: String(url || ""), options: options || {} });
    },
    eval: function (url, script, options) {
      return __hostEffect("browser", {
        action: "eval",
        url: String(url || ""),
        script: String(script || ""),
        options: options || {},
      });
    },
    getCookies: function (domain, options) {
      return __hostEffect("browser", {
        action: "getCookies",
        domain: String(domain || ""),
        options: options || {},
      });
    },
  };

  class Webview {
    constructor(url) {
      this._url = String(url || "");
    }
    get url() {
      return this._url;
    }
    loadUrl(url) {
      this._url = String(url || this._url || "");
      return global.Browser.open(this._url);
    }
    evaluateJavaScript(script) {
      return global.Browser.eval(this._url || "", String(script || ""));
    }
    evalJs(script) {
      return this.evaluateJavaScript(script);
    }
    getCookies(url) {
      const target = String(url || this._url || "");
      return global.Browser.getCookies(target);
    }
    clearCookies(url) {
      return global.Network.deleteCookies(String(url || this._url || ""));
    }
    close() {
      return Promise.resolve();
    }
  }
  global.Webview = Webview;

  global.Storage = {
    get: function (key) {
      const k = String(key || "").trim();
      return __hostEffect("storage", { op: "get", key: k }).then(function (val) {
        if (k === "__gamanga_is_logged" || k.indexOf("__gamanga_host_") === 0) {
          return val;
        }
        if (val === null || val === undefined) {
          delete __kvCache[k];
        } else {
          __kvCache[k] = val;
        }
        return val;
      });
    },
    set: function (key, value) {
      const k = String(key || "").trim();
      const norm = __normalizeForJson(value, 0);
      return __hostEffect("storage", { op: "set", key: k, value: norm }).then(function (res) {
        if (res === true && k !== "__gamanga_is_logged" && k.indexOf("__gamanga_host_") !== 0) {
          __kvCache[k] = norm;
        }
        return res;
      });
    },
    delete: function (key) {
      const k = String(key || "").trim();
      return __hostEffect("storage", { op: "delete", key: k }).then(function (res) {
        if (res === true && k !== "__gamanga_is_logged" && k.indexOf("__gamanga_host_") !== 0) {
          delete __kvCache[k];
        }
        return res;
      });
    },
  };

  global.Guard = {
    report: function (kind, retryAfterSec) {
      return __hostEffect("guard", {
        kind: String(kind || "rate_limit"),
        retryAfterSec: Number(retryAfterSec || 0),
      });
    },
  };

  class Comic {
    constructor(obj) {
      Object.assign(this, obj || {});
    }
  }

  class ComicDetails {
    constructor(obj) {
      Object.assign(this, obj || {});
    }
  }

  class ImageLoadingConfig {
    constructor(obj) {
      Object.assign(this, obj || {});
    }
  }

  class Comment {
    constructor(obj) {
      Object.assign(this, obj || {});
    }
  }

  class ComicSource {
    constructor() {
      this.name = "";
      this.key = "";
      this.version = "1.0.0";
      this.minAppVersion = "1.0.0";
      this.url = "";
    }
    // CONSTRAINT: Venera scripts call loadData/saveData/deleteData/loadSetting synchronously
    // (while async callers using `await` also resolve plain values seamlessly).
    loadData(key) {
      const k = "data:" + String(key == null ? "" : key).trim();
      return Object.prototype.hasOwnProperty.call(__kvCache, k) ? __kvCache[k] : null;
    }
    saveData(key, value) {
      const k = "data:" + String(key == null ? "" : key).trim();
      const norm = __normalizeForJson(value, 0);
      __kvCache[k] = norm;
      __kvOps.push({ op: "set", key: k, value: norm });
      return true;
    }
    deleteData(key) {
      const k = "data:" + String(key == null ? "" : key).trim();
      delete __kvCache[k];
      __kvOps.push({ op: "delete", key: k });
      return true;
    }
    loadSetting(key) {
      const rawKey = String(key == null ? "" : key).trim();
      const k = "setting:" + rawKey;
      if (Object.prototype.hasOwnProperty.call(__kvCache, k)) {
        const stored = __kvCache[k];
        if (stored !== null && stored !== undefined) {
          return stored;
        }
      }
      if (this.settings && typeof this.settings === "object") {
        const def = this.settings[rawKey];
        if (def && typeof def === "object" && def.default !== undefined) {
          return def.default;
        }
      }
      return null;
    }
    get isLogged() {
      if (Object.prototype.hasOwnProperty.call(__kvCache, "__gamanga_is_logged")) {
        return Boolean(__kvCache["__gamanga_is_logged"]);
      }
      const keys = ["token", "cookie", "cookies", "account"];
      for (let i = 0; i < keys.length; i++) {
        const v = this.loadData(keys[i]);
        if (typeof v === "string") {
          if (v.trim().length > 0) return true;
        } else if (v) {
          return true;
        }
      }
      return false;
    }
    translate(key) {
      const k = String(key == null ? "" : key);
      const t = this.translation;
      if (t && typeof t === "object") {
        const localeMap = t[global.APP.locale] || t["zh_CN"] || t["en_US"] || t["en"];
        if (localeMap && typeof localeMap === "object" && localeMap[k] != null) {
          return String(localeMap[k]);
        }
      }
      return k;
    }
  }

  global.Comic = Comic;
  global.ComicDetails = ComicDetails;
  global.ImageLoadingConfig = ImageLoadingConfig;
  global.Comment = Comment;
  global.ComicSource = ComicSource;
  global.__gamangaActiveSource = null;

  function __isPluginScriptUrl(rawUrl) {
    if (typeof rawUrl !== "string") return false;
    const trimmed = rawUrl.trim();
    if (!/^https?:\/\//i.test(trimmed)) return false;
    const pathPart = trimmed.split(/[?#]/)[0];
    return /\.(?:m|c)?js$/i.test(pathPart) || /\.ts$/i.test(pathPart);
  }

  function __normalizeSiteCandidate(raw) {
    if (typeof raw !== "string") return "";
    const trimmed = raw.trim();
    if (!trimmed) return "";
    if (/^https?:\/\//i.test(trimmed)) {
      if (__isPluginScriptUrl(trimmed)) return "";
      return trimmed.replace(/\/+$/, "");
    }
    const stripped = trimmed
      .replace(/^\*+\./, "")
      .replace(/^\.+/, "")
      .split(/[/?#]/)[0]
      .replace(/\.+$/, "");
    if (/^[a-z0-9-]+(?:\.[a-z0-9-]+)+(?::\d+)?$/i.test(stripped)) {
      return "https://" + stripped;
    }
    return "";
  }

  function __extractOriginFromUrl(raw) {
    if (typeof raw !== "string") return "";
    const m = raw.trim().match(/^(https?:\/\/[^/?#]+)/i);
    return m ? m[1] : "";
  }

  function __isLikelyApiOnlyUrl(normalizedUrl, defaultApiUrl) {
    if (!normalizedUrl) return false;
    if (defaultApiUrl && normalizedUrl.toLowerCase() === defaultApiUrl.toLowerCase()) {
      return true;
    }
    const m = normalizedUrl.match(/^https?:\/\/([^/:?#]+)/i);
    if (!m) return false;
    const firstLabel = m[1].split(".")[0] || "";
    return /^(?:[a-z0-9-]*api\d*|gateway)$/i.test(firstLabel);
  }

  function __extractSiteUrl(src) {
    const primaryCandidates = [
      src && src.capabilities && src.capabilities.siteUrl,
      src && src.siteUrl,
    ];
    if (src && src.comic && src.comic.link && Array.isArray(src.comic.link.domains)) {
      for (let j = 0; j < src.comic.link.domains.length; j++) {
        primaryCandidates.push(src.comic.link.domains[j]);
      }
    }
    primaryCandidates.push(
      src && src.account && src.account.loginWithWebview && __extractOriginFromUrl(src.account.loginWithWebview.url),
      src && src.account && __extractOriginFromUrl(src.account.registerWebsite)
    );
    for (let i = 0; i < primaryCandidates.length; i++) {
      const resolved = __normalizeSiteCandidate(primaryCandidates[i]);
      if (resolved) return resolved;
    }
    const defaultApi = __normalizeSiteCandidate(src && src.constructor && src.constructor.defaultApiUrl);
    const fallbackCandidates = [
      src && src.baseUrl,
      src && src.constructor && src.constructor.baseUrl,
      src && src.url,
    ];
    let apiFallback = "";
    for (let i = 0; i < fallbackCandidates.length; i++) {
      const resolved = __normalizeSiteCandidate(fallbackCandidates[i]);
      if (!resolved) continue;
      if (__isLikelyApiOnlyUrl(resolved, defaultApi)) {
        if (!apiFallback) apiFallback = resolved;
        continue;
      }
      return resolved;
    }
    return apiFallback;
  }

  function __extractAccountSchema(src) {
    const acc = src && src.account;
    if (!acc || typeof acc !== "object") return null;
    const webview = acc.loginWithWebview && typeof acc.loginWithWebview === "object"
      ? {
          url: typeof acc.loginWithWebview.url === "string"
            ? acc.loginWithWebview.url.trim().slice(0, 2048)
            : "",
          hasCheckStatus: typeof acc.loginWithWebview.checkStatus === "function",
          hasOnLoginSuccess: typeof acc.loginWithWebview.onLoginSuccess === "function",
        }
      : null;
    const cookies = acc.loginWithCookies && typeof acc.loginWithCookies === "object"
      ? {
          fields: Array.isArray(acc.loginWithCookies.fields)
            ? acc.loginWithCookies.fields
                .slice(0, 16)
                .map(function (f) { return String(f == null ? "" : f).trim().slice(0, 128); })
                .filter(Boolean)
            : [],
          hasValidate: typeof acc.loginWithCookies.validate === "function",
        }
      : null;
    return {
      hasLogin: typeof acc.login === "function",
      loginWithWebview: webview,
      loginWithCookies: cookies,
      hasLogout: typeof acc.logout === "function",
      registerWebsite: typeof acc.registerWebsite === "string"
        ? acc.registerWebsite.trim().slice(0, 2048)
        : "",
    };
  }

  function __splitOptionItem(raw) {
    const s = String(raw == null ? "" : raw).trim();
    if (!s) return null;
    const dash = s.lastIndexOf("-");
    if (dash > 0) {
      const v = s.slice(0, dash).trim();
      const l = s.slice(dash + 1).trim() || v;
      return { value: v.slice(0, 128), label: l.slice(0, 128) };
    }
    return { value: s.slice(0, 128), label: s.slice(0, 128) };
  }

  function __parseDiscoverOptionList(rawList) {
    if (!Array.isArray(rawList)) return [];
    const out = [];
    for (let i = 0; i < rawList.length && out.length < 64; i++) {
      const item = rawList[i];
      if (typeof item === "string") {
        const parsed = __splitOptionItem(item);
        if (parsed) out.push(parsed);
      } else if (item && typeof item === "object") {
        const v = String(item.value == null ? "" : item.value).trim();
        const l = String(item.label == null ? v : item.label).trim() || v;
        if (!v && !l) continue;
        out.push({ value: v.slice(0, 128), label: l.slice(0, 128) });
      }
    }
    return out;
  }

  function __extractDiscoverFilters(rawFilters) {
    if (!Array.isArray(rawFilters)) return [];
    const out = [];
    for (let i = 0; i < rawFilters.length && out.length < 12; i++) {
      const f = rawFilters[i];
      if (!f || typeof f !== "object") continue;
      const options = __parseDiscoverOptionList(f.options);
      if (options.length === 0) continue;
      const key = String(f.key || ("filter_" + i)).trim().slice(0, 64);
      const label = String(f.label || key).trim().slice(0, 64);
      const defVal = f.default !== undefined && f.default !== null
        ? String(f.default).trim().slice(0, 128)
        : (options[0] ? options[0].value : "");
      out.push({ key: key, label: label, options: options, defaultValue: defVal });
    }
    return out;
  }

  function __extractDiscoverSchema(src) {
    const tabs = [];
    if (Array.isArray(src.explore)) {
      for (let i = 0; i < src.explore.length && tabs.length < 32; i++) {
        const page = src.explore[i];
        if (!page || typeof page !== "object") continue;
        if (typeof page.load !== "function" && typeof page.loadNext !== "function") continue;
        const type = String(page.type || "multiPageComicList").trim();
        // CONSTRAINT: 对齐 Venera 官方协议，load 优先于 loadNext；仅在未提供 load 时使用 loadNext 游标模式。
        const usesCursor = typeof page.load !== "function" && typeof page.loadNext === "function";
        const supportsPagination = usesCursor || type === "multiPageComicList" || type === "mixed";
        tabs.push({
          id: "explore:" + i,
          title: String(page.title || ("发现 " + (i + 1))).trim().slice(0, 64),
          subtitle: typeof page.subtitle === "string" ? page.subtitle.trim().slice(0, 128) : "",
          kind: "venera_explore",
          type: type,
          supportsPagination: supportsPagination,
          usesCursor: usesCursor,
          filters: __extractDiscoverFilters(page.filters),
        });
      }
    }
    const nativeDiscover = src.discover;
    if (typeof nativeDiscover === "function") {
      tabs.push({
        id: "discover:default",
        title: "发现",
        subtitle: "",
        kind: "gamanga_discover",
        type: "native",
        supportsPagination: true,
        usesCursor: false,
        filters: [],
      });
    } else if (nativeDiscover && typeof nativeDiscover === "object") {
      const list = Array.isArray(nativeDiscover.tabs)
        ? nativeDiscover.tabs
        : (Array.isArray(nativeDiscover.sections) ? nativeDiscover.sections : null);
      if (list) {
        const seenTabIds = Object.create(null);
        for (let i = 0; i < list.length && tabs.length < 32; i++) {
          const item = list[i];
          if (!item || typeof item !== "object") continue;
          if (typeof item.load !== "function" && typeof item.loadNext !== "function") continue;
          let rawId = String(item.id || i).trim().slice(0, 64);
          if (!rawId) rawId = String(i);
          if (seenTabIds[rawId]) {
            rawId = rawId.slice(0, 56) + "_" + i;
          }
          seenTabIds[rawId] = true;
          const usesCursor = typeof item.load !== "function" && typeof item.loadNext === "function";
          tabs.push({
            id: "discover:" + rawId,
            title: String(item.title || ("发现 " + (i + 1))).trim().slice(0, 64),
            subtitle: typeof item.subtitle === "string" ? item.subtitle.trim().slice(0, 128) : "",
            kind: "gamanga_discover",
            type: "native",
            supportsPagination: item.supportsPagination !== false,
            usesCursor: usesCursor,
            filters: __extractDiscoverFilters(item.filters || nativeDiscover.filters),
          });
        }
      } else if (typeof nativeDiscover.load === "function" || typeof nativeDiscover.loadNext === "function") {
        tabs.push({
          id: "discover:default",
          title: String(nativeDiscover.title || "发现").trim().slice(0, 64),
          subtitle: typeof nativeDiscover.subtitle === "string" ? nativeDiscover.subtitle.trim().slice(0, 128) : "",
          kind: "gamanga_discover",
          type: "native",
          supportsPagination: nativeDiscover.supportsPagination !== false,
          usesCursor: typeof nativeDiscover.load !== "function" && typeof nativeDiscover.loadNext === "function",
          filters: __extractDiscoverFilters(nativeDiscover.filters),
        });
      }
    }

    let category = null;
    if (src.category && typeof src.category === "object") {
      const rawParts = Array.isArray(src.category.parts) ? src.category.parts : [];
      const parts = [];
      for (let i = 0; i < rawParts.length && parts.length < 32; i++) {
        const p = rawParts[i];
        if (!p || typeof p !== "object") continue;
        const cats = Array.isArray(p.categories)
          ? p.categories.slice(0, 128).map(function (c) { return String(c == null ? "" : c).trim().slice(0, 128); }).filter(Boolean)
          : [];
        if (cats.length === 0) continue;
        const params = Array.isArray(p.categoryParams)
          ? p.categoryParams.slice(0, 128).map(function (c) { return String(c == null ? "" : c).trim().slice(0, 128); })
          : [];
        parts.push({
          name: String(p.name || ("分类 " + (i + 1))).trim().slice(0, 64),
          itemType: String(p.itemType || "category").trim().toLowerCase(),
          categories: cats,
          categoryParams: params,
        });
      }
      const optionGroups = [];
      const rawOptionList = src.categoryComics && Array.isArray(src.categoryComics.optionList)
        ? src.categoryComics.optionList
        : [];
      for (let i = 0; i < rawOptionList.length && optionGroups.length < 12; i++) {
        const g = rawOptionList[i];
        if (!g || typeof g !== "object") continue;
        const opts = __parseDiscoverOptionList(g.options);
        if (opts.length === 0) continue;
        optionGroups.push({
          label: String(g.label || ("筛选 " + (i + 1))).trim().slice(0, 64),
          options: opts,
          showWhen: Array.isArray(g.showWhen) ? g.showWhen.slice(0, 64).map(String) : [],
          notShowWhen: Array.isArray(g.notShowWhen) ? g.notShowWhen.slice(0, 64).map(String) : [],
        });
      }
      const rankingOptions = src.categoryComics &&
        src.categoryComics.ranking &&
        typeof src.categoryComics.ranking.load === "function"
        ? __parseDiscoverOptionList(src.categoryComics.ranking.options)
        : [];
      const hasCatLoader = !!(src.categoryComics && typeof src.categoryComics.load === "function");
      if ((parts.length > 0 && hasCatLoader) || rankingOptions.length > 0) {
        category = {
          title: String(src.category.title || "分类").trim().slice(0, 64),
          parts: hasCatLoader ? parts : [],
          optionGroups: optionGroups,
          rankingOptions: rankingOptions,
        };
      }
    }

    return {
      tabs: tabs,
      category: category,
    };
  }

  function __serializeSettingsSchema(src) {
    const raw = src && src.settings;
    if (!raw || typeof raw !== "object") return null;
    const out = {};
    const keys = Object.keys(raw);
    for (let i = 0; i < keys.length; i++) {
      const k = keys[i];
      const item = raw[k];
      if (!item || typeof item !== "object") continue;
      const copy = {};
      const itemKeys = Object.keys(item);
      for (let j = 0; j < itemKeys.length; j++) {
        const ik = itemKeys[j];
        if (ik === "callback") continue;
        if (ik === "validator") {
          if (item.validator instanceof RegExp) {
            copy.validator = item.validator.source;
          } else if (typeof item.validator === "string") {
            copy.validator = item.validator;
          }
          continue;
        }
        if (ik === "title" && typeof item.title === "string") {
          copy.title = typeof src.translate === "function" ? src.translate(item.title) : item.title;
          continue;
        }
        copy[ik] = item[ik];
      }
      if (typeof item.callback === "function") copy.hasCallback = true;
      out[k] = copy;
    }
    return out;
  }

  global.__gamanga_get_settings_schema = function () {
    const src = global.__gamangaActiveSource;
    if (!src) return "null";
    return JSON.stringify(__serializeSettingsSchema(src));
  };

  global.__gamanga_extract_manifest = function () {
    const src = global.__gamangaActiveSource;
    if (!src) {
      throw new Error("No ComicSource instance registered");
    }
    const discoverSchema = __extractDiscoverSchema(src);
    const hasDiscover = discoverSchema.tabs.length > 0 || discoverSchema.category !== null;
    return JSON.stringify({
      key: String(src.key || ""),
      name: String(src.name || ""),
      version: String(src.version || "1.0.0"),
      minAppVersion: String(src.minAppVersion || "1.0.0"),
      url: String(src.url || ""),
      siteUrl: __extractSiteUrl(src),
      capabilities: src.capabilities || null,
      settings: __serializeSettingsSchema(src),
      hasSearch: !!(src.search && (typeof src.search.load === "function" || typeof src.search.loadNext === "function")),
      hasSearchLoadNext: !!(src.search && typeof src.search.loadNext === "function"),
      searchOptionList: Array.isArray(src.search && src.search.optionList) ? src.search.optionList : [],
      hasComic: !!(src.comic && typeof src.comic.loadInfo === "function"),
      hasEp: !!(src.comic && typeof src.comic.loadEp === "function"),
      hasImageLoad: !!(src.comic && typeof src.comic.onImageLoad === "function"),
      hasThumbnailLoad: !!(src.comic && typeof src.comic.onThumbnailLoad === "function"),
      hasExplore: hasDiscover,
      discoverSchema: discoverSchema,
      hasAccount: !!src.account,
      accountSchema: __extractAccountSchema(src),
    });
  };

  function __extractDefaultOptions(optionList) {
    if (!Array.isArray(optionList) || optionList.length === 0) return [];
    return optionList.map(function (item) {
      if (!item || typeof item !== "object") return "";
      const type = String(item.type || "select").toLowerCase();
      if (type === "multi-select") {
        if (Array.isArray(item.default)) {
          return item.default.map(function (v) { return String(v); });
        }
        if (typeof item.default === "string" && item.default.length > 0) {
          return [item.default];
        }
        return [];
      }
      if (item.default !== undefined && item.default !== null) {
        return Array.isArray(item.default)
          ? (item.default.length > 0 ? String(item.default[0]) : "")
          : String(item.default);
      }
      if (Array.isArray(item.options) && item.options.length > 0) {
        const first = String(item.options[0] || "");
        const dash = first.indexOf("-");
        return dash >= 0 ? first.slice(0, dash) : first;
      }
      return "";
    });
  }

  const __IMAGE_CALLBACK_LIMIT = 4096;
  const __imageCallbacks = new Map();
  let __imageCallbackSeq = 0;

  function __registerImageCallback(fn) {
    const id = "icb_" + (++__imageCallbackSeq);
    __imageCallbacks.set(id, fn);
    while (__imageCallbacks.size > __IMAGE_CALLBACK_LIMIT) {
      const oldest = __imageCallbacks.keys().next().value;
      if (oldest === undefined) break;
      __imageCallbacks.delete(oldest);
    }
    return id;
  }

  function __wrapImageLoadConfig(res) {
    if (!res || typeof res !== "object") return {};
    const copy = {};
    const keys = Object.keys(res);
    for (let i = 0; i < keys.length; i++) {
      const k = keys[i];
      if (k === "onResponse" && typeof res[k] === "function") {
        copy.onResponseId = __registerImageCallback(res[k]);
      } else if (k === "modifyImage" && typeof res[k] === "function") {
        copy.modifyImageFnId = __registerImageCallback(res[k]);
      } else if (k === "onLoadFailed" && typeof res[k] === "function") {
        copy.onLoadFailedId = __registerImageCallback(res[k]);
      } else if (typeof res[k] !== "function") {
        copy[k] = res[k];
      }
    }
    return copy;
  }

  const __MAX_IMAGE_DIM = 16384;
  const __MAX_IMAGE_OPS = 16384;

  function __toImgInt(v) {
    const n = Number(v);
    return Number.isFinite(n) ? Math.floor(n) : 0;
  }

  function __clipBlitOp(op, rx, ry, rw, rh, shiftX, shiftY) {
    const rot = op.rot & 3;
    const dw = (rot & 1) === 1 ? op.sh : op.sw;
    const dh = (rot & 1) === 1 ? op.sw : op.sh;
    const ix0 = Math.max(op.dx, rx);
    const iy0 = Math.max(op.dy, ry);
    const ix1 = Math.min(op.dx + dw, rx + rw);
    const iy1 = Math.min(op.dy + dh, ry + rh);
    if (ix0 >= ix1 || iy0 >= iy1) return null;
    const lx = ix0 - op.dx;
    const ly = iy0 - op.dy;
    const lw = ix1 - ix0;
    const lh = iy1 - iy0;
    let nsx = op.sx;
    let nsy = op.sy;
    let nsw = lw;
    let nsh = lh;
    if (rot === 0) {
      nsx = op.sx + lx;
      nsy = op.sy + ly;
    } else if (rot === 1) {
      nsx = op.sx + ly;
      nsy = op.sy + (op.sh - lx - lw);
      nsw = lh;
      nsh = lw;
    } else if (rot === 2) {
      nsx = op.sx + (op.sw - lx - lw);
      nsy = op.sy + (op.sh - ly - lh);
    } else {
      nsx = op.sx + (op.sw - ly - lh);
      nsy = op.sy + lx;
      nsw = lh;
      nsh = lw;
    }
    return {
      sx: nsx,
      sy: nsy,
      sw: nsw,
      sh: nsh,
      dx: ix0 + shiftX,
      dy: iy0 + shiftY,
      rot: rot,
    };
  }

  class VirtualImage {
    constructor(width, height, ops) {
      this.width = Math.max(0, Math.min(__MAX_IMAGE_DIM, __toImgInt(width)));
      this.height = Math.max(0, Math.min(__MAX_IMAGE_DIM, __toImgInt(height)));
      this._ops = Array.isArray(ops) ? ops : [];
    }

    static empty(width, height) {
      return new VirtualImage(width, height, []);
    }

    static _fromSource(width, height) {
      const w = Math.max(0, Math.min(__MAX_IMAGE_DIM, __toImgInt(width)));
      const h = Math.max(0, Math.min(__MAX_IMAGE_DIM, __toImgInt(height)));
      return new VirtualImage(w, h, [{ sx: 0, sy: 0, sw: w, sh: h, dx: 0, dy: 0, rot: 0 }]);
    }

    copyRange(x, y, width, height) {
      const rx = __toImgInt(x);
      const ry = __toImgInt(y);
      const rw = Math.max(0, Math.min(__MAX_IMAGE_DIM, __toImgInt(width)));
      const rh = Math.max(0, Math.min(__MAX_IMAGE_DIM, __toImgInt(height)));
      const nextOps = [];
      for (let i = 0; i < this._ops.length; i++) {
        const clipped = __clipBlitOp(this._ops[i], rx, ry, rw, rh, -rx, -ry);
        if (clipped) nextOps.push(clipped);
      }
      return new VirtualImage(rw, rh, nextOps);
    }

    copyAndRotate90() {
      const srcH = this.height;
      const nextOps = [];
      for (let i = 0; i < this._ops.length; i++) {
        const op = this._ops[i];
        const rot = op.rot & 3;
        const dh = (rot & 1) === 1 ? op.sw : op.sh;
        nextOps.push({
          sx: op.sx,
          sy: op.sy,
          sw: op.sw,
          sh: op.sh,
          dx: srcH - op.dy - dh,
          dy: op.dx,
          rot: (rot + 1) & 3,
        });
      }
      return new VirtualImage(this.height, this.width, nextOps);
    }

    fillImageRangeAt(x, y, other, srcX, srcY, width, height) {
      if (!(other instanceof VirtualImage)) {
        throw new Error("fillImageRangeAt requires a valid Image instance");
      }
      const dx0 = __toImgInt(x);
      const dy0 = __toImgInt(y);
      const cropped = other.copyRange(srcX, srcY, width, height);
      for (let i = 0; i < cropped._ops.length; i++) {
        const op = cropped._ops[i];
        const shifted = {
          sx: op.sx,
          sy: op.sy,
          sw: op.sw,
          sh: op.sh,
          dx: op.dx + dx0,
          dy: op.dy + dy0,
          rot: op.rot,
        };
        const clipped = __clipBlitOp(shifted, 0, 0, this.width, this.height, 0, 0);
        if (clipped) {
          if (this._ops.length >= __MAX_IMAGE_OPS) {
            throw new Error("modifyImage exceeded max block ops limit");
          }
          this._ops.push(clipped);
        }
      }
    }

    fillImageAt(x, y, other) {
      if (!(other instanceof VirtualImage)) {
        throw new Error("fillImageAt requires a valid Image instance");
      }
      this.fillImageRangeAt(x, y, other, 0, 0, other.width, other.height);
    }
  }

  function __redactAccountSecrets(message, secrets) {
    let out = String(message || "");
    if (!Array.isArray(secrets)) return out;
    const expanded = [];
    for (let i = 0; i < secrets.length; i++) {
      const s = String(secrets[i] == null ? "" : secrets[i]);
      if (s.length >= 3) {
        expanded.push(s);
        try {
          const enc = encodeURIComponent(s);
          if (enc.length >= 3 && enc !== s) expanded.push(enc);
        } catch (_) {}
      }
    }
    expanded.sort(function (a, b) { return b.length - a.length; });
    for (let i = 0; i < expanded.length; i++) {
      const s = expanded[i];
      if (out.indexOf(s) >= 0) {
        out = out.split(s).join("[REDACTED]");
      }
    }
    return out;
  }

  function __resolveMethod(src, method) {
    if (method === "init") {
      return typeof src.init === "function" ? function () { return src.init(); } : function () { return null; };
    }
    if (method === "getSettingsSchema") {
      return function () {
        return __serializeSettingsSchema(src);
      };
    }
    if (method === "invokeDialogAction") {
      return function (args) {
        const id = String(args && args.actionId || "");
        const cb = __dialogCallbacks[id];
        if (typeof cb !== "function") return null;
        delete __dialogCallbacks[id];
        return cb();
      };
    }
    if (method === "search") {
      return function (args) {
        const optionDefs = Array.isArray(src.search && src.search.optionList) ? src.search.optionList : [];
        const opts =
          Array.isArray(args.options) && args.options.length > 0
            ? args.options
            : __extractDefaultOptions(optionDefs);
        const hasNextArg = args.next !== undefined && args.next !== null && String(args.next).length > 0;
        if (hasNextArg && src.search && typeof src.search.loadNext === "function") {
          return src.search.loadNext(args.keyword || "", opts, String(args.next));
        }
        if (src.search && typeof src.search.load === "function") {
          return src.search.load(args.keyword || "", opts, Number(args.page || 1));
        }
        if (src.search && typeof src.search.loadNext === "function") {
          return src.search.loadNext(args.keyword || "", opts, hasNextArg ? String(args.next) : null);
        }
        throw new Error("Plugin does not implement search");
      };
    }
    if (method === "loadInfo" || method === "detail") {
      return function (args) {
        if (src.comic && typeof src.comic.loadInfo === "function") {
          return src.comic.loadInfo(String(args.id || ""), Boolean(args.forceRefresh));
        }
        throw new Error("Plugin does not implement comic.loadInfo");
      };
    }
    if (method === "loadEp" || method === "pages") {
      return function (args) {
        if (src.comic && typeof src.comic.loadEp === "function") {
          const epId = args.epId === null || args.epId === undefined ? null : String(args.epId);
          return src.comic.loadEp(String(args.comicId || ""), epId);
        }
        throw new Error("Plugin does not implement comic.loadEp");
      };
    }
    if (method === "onThumbnailLoad") {
      return async function (args) {
        if (src.comic && typeof src.comic.onThumbnailLoad === "function") {
          const res = await src.comic.onThumbnailLoad(String(args.url || ""));
          return __wrapImageLoadConfig(res);
        }
        return {};
      };
    }
    if (method === "invokeImageOnResponse") {
      return async function (args) {
        const cbId = String(args.callbackId || "");
        const fn = __imageCallbacks.get(cbId);
        if (typeof fn !== "function") {
          throw new Error("Image onResponse callback expired: " + cbId);
        }
        const buf = __native_b64_decode(String(args.dataBase64 || ""));
        const out = await fn(buf);
        if (out instanceof ArrayBuffer || ArrayBuffer.isView(out)) {
          return __native_b64_encode(__toBytesInput(out));
        }
        throw new Error("onResponse must return ArrayBuffer or TypedArray");
      };
    }
    if (method === "invokeImageOnLoadFailed") {
      return async function (args) {
        const cbId = String(args.callbackId || "");
        const fn = __imageCallbacks.get(cbId);
        if (typeof fn !== "function") {
          return null;
        }
        const res = await fn();
        if (!res || typeof res !== "object") {
          return null;
        }
        return __wrapImageLoadConfig(res);
      };
    }
    if (method === "invokeSettingCallback") {
      return async function (args) {
        const key = String(args.key || "").trim();
        const def = src.settings && typeof src.settings === "object" ? src.settings[key] : null;
        if (!def || typeof def.callback !== "function") {
          throw new Error("Setting callback not found: " + key);
        }
        const res = await def.callback.call(src);
        return typeof res === "string" ? res : true;
      };
    }
    if (method === "planModifyImage") {
      return async function (args) {
        const width = __toImgInt(args.width);
        const height = __toImgInt(args.height);
        if (width <= 0 || height <= 0 || width > __MAX_IMAGE_DIM || height > __MAX_IMAGE_DIM) {
          throw new Error("Invalid image dimensions for modifyImage: " + width + "x" + height);
        }
        let fn = null;
        if (args.callbackId) {
          fn = __imageCallbacks.get(String(args.callbackId));
          if (typeof fn !== "function") {
            throw new Error("Image modifyImage callback expired");
          }
        } else {
          const script = String(args.script || "");
          // CONSTRAINT: Evaluate modifyImage in a strict function scope with VirtualImage bound as Image inside the plugin isolate.
          const factory = new Function(
            "Image",
            "\"use strict\";\n" + script + "\n; return typeof modifyImage === 'function' ? modifyImage : null;"
          );
          fn = factory(VirtualImage);
          if (typeof fn !== "function") {
            throw new Error("modifyImage script must define function modifyImage(image)");
          }
        }
        const inputImg = VirtualImage._fromSource(width, height);
        const out = await fn(inputImg);
        if (!(out instanceof VirtualImage)) {
          throw new Error("modifyImage must return an Image instance");
        }
        if (out.width <= 0 || out.height <= 0) {
          throw new Error("modifyImage returned an empty Image");
        }
        return {
          out_width: out.width,
          out_height: out.height,
          ops: out._ops,
        };
      };
    }
    if (method === "onImageLoad") {
      return async function (args) {
        if (src.comic && typeof src.comic.onImageLoad === "function") {
          const epId = args.epId === null || args.epId === undefined ? null : String(args.epId);
          const res = await src.comic.onImageLoad(String(args.url || ""), String(args.comicId || ""), epId);
          return __wrapImageLoadConfig(res);
        }
        return {};
      };
    }
    if (method === "onImageLoadBatch") {
      return async function (args) {
        const urls = Array.isArray(args.urls) ? args.urls : [];
        const comicId = String(args.comicId || "");
        const epId = args.epId === null || args.epId === undefined ? null : String(args.epId);
        if (!src.comic || typeof src.comic.onImageLoad !== "function") {
          return urls.map(function () { return {}; });
        }
        const out = [];
        for (let i = 0; i < urls.length; i++) {
          const res = await src.comic.onImageLoad(String(urls[i] || ""), comicId, epId);
          out.push(__wrapImageLoadConfig(res));
        }
        return out;
      };
    }
    if (method === "discoverLoad") {
      return async function (args) {
        const tabId = String(args.tabId || "").trim();
        const page = Number(args.page || 1);
        const nextCursor = args.next === undefined || args.next === null ? null : String(args.next);
        const filters = args.filters && typeof args.filters === "object" ? args.filters : {};

        function parseViewMore(vm) {
          const empty = { moreCategory: null, moreCategoryParam: null, moreSearchKeyword: null, moreSearchOptions: null };
          if (!vm) return empty;
          if (typeof vm === "string") {
            if (vm.indexOf("category:") === 0) {
              return { moreCategory: vm.slice(9).trim() || null, moreCategoryParam: null, moreSearchKeyword: null, moreSearchOptions: null };
            }
            if (vm.indexOf("search:") === 0) {
              return { moreCategory: null, moreCategoryParam: null, moreSearchKeyword: vm.slice(7).trim() || null, moreSearchOptions: null };
            }
            return { moreCategory: vm.trim() || null, moreCategoryParam: null, moreSearchKeyword: null, moreSearchOptions: null };
          }
          if (typeof vm === "object") {
            const p = String(vm.page || "").toLowerCase();
            const attrs = vm.attributes && typeof vm.attributes === "object" ? vm.attributes : vm;
            if (p === "search") {
              return {
                moreCategory: null,
                moreCategoryParam: null,
                moreSearchKeyword: String(attrs.keyword || attrs.query || "").trim() || null,
                moreSearchOptions: Array.isArray(attrs.options) ? attrs.options.map(String) : null,
              };
            }
            if (p === "category" || attrs.category) {
              return {
                moreCategory: String(attrs.category || "").trim() || null,
                moreCategoryParam: attrs.param != null ? String(attrs.param) : null,
                moreSearchKeyword: null,
                moreSearchOptions: null,
              };
            }
          }
          return empty;
        }

        const seenSectionIds = Object.create(null);
        function normalizeSection(sec, idx) {
          if (!sec || typeof sec !== "object") return null;
          const comics = Array.isArray(sec.comics)
            ? sec.comics.slice(0, 200)
            : (Array.isArray(sec.items) ? sec.items.slice(0, 200) : []);
          const vm = parseViewMore(sec.viewMore || sec.more);
          const layout = String(sec.layout || "row").trim().toLowerCase();
          let sectionId = String(sec.id || ("sec_p" + page + "_" + idx)).slice(0, 64);
          if (seenSectionIds[sectionId]) {
            sectionId = sectionId.slice(0, 54) + "_p" + page + "_" + idx;
          }
          seenSectionIds[sectionId] = true;
          return {
            id: sectionId,
            title: String(sec.title || ("精选 " + (idx + 1))).trim().slice(0, 128),
            subtitle: typeof sec.subtitle === "string" ? sec.subtitle.trim().slice(0, 160) : "",
            layout: layout,
            comics: comics,
            moreCategory: vm.moreCategory,
            moreCategoryParam: vm.moreCategoryParam,
            moreSearchKeyword: vm.moreSearchKeyword,
            moreSearchOptions: vm.moreSearchOptions || null,
          };
        }

        if (tabId.indexOf("explore:") === 0) {
          const idx = parseInt(tabId.slice(8), 10);
          const def = Array.isArray(src.explore) && idx >= 0 && idx < src.explore.length
            ? src.explore[idx]
            : null;
          if (!def) throw new Error("Explore tab not found: " + tabId);
          const raw = typeof def.load === "function"
            ? await def.load(page)
            : await def.loadNext(nextCursor);
          const mode = String(def.type || "multiPageComicList");
          if (mode === "multiPartPage") {
            const arr = Array.isArray(raw) ? raw : [];
            const sections = [];
            for (let i = 0; i < arr.length && sections.length < 64; i++) {
              const s = normalizeSection(arr[i], i);
              if (s && s.comics.length > 0) sections.push(s);
            }
            return { sections: sections, comics: [], hasMore: false, maxPage: 1, next: null };
          }
          if (mode === "singlePageWithMultiPart") {
            const sections = [];
            if (raw && typeof raw === "object" && !Array.isArray(raw)) {
              const keys = Object.keys(raw);
              for (let i = 0; i < keys.length && sections.length < 64; i++) {
                const k = keys[i];
                const list = Array.isArray(raw[k]) ? raw[k].slice(0, 200) : [];
                if (list.length > 0) {
                  sections.push({
                    id: "part_" + i,
                    title: String(k).trim().slice(0, 128),
                    subtitle: "",
                    layout: "row",
                    comics: list,
                    moreCategory: null,
                    moreCategoryParam: null,
                    moreSearchKeyword: null,
                  });
                }
              }
            }
            return { sections: sections, comics: [], hasMore: false, maxPage: 1, next: null };
          }
          if (mode === "mixed") {
            const data = raw && Array.isArray(raw.data) ? raw.data : (Array.isArray(raw) ? raw : []);
            const sections = [];
            const flatComics = [];
            for (let i = 0; i < data.length && sections.length < 64; i++) {
              const entry = data[i];
              if (Array.isArray(entry)) {
                for (let j = 0; j < entry.length && flatComics.length < 200; j++) {
                  flatComics.push(entry[j]);
                }
              } else if (entry && typeof entry === "object" && Array.isArray(entry.comics)) {
                const s = normalizeSection(entry, sections.length);
                if (s && s.comics.length > 0) sections.push(s);
              }
            }
            const maxPage = raw && typeof raw.maxPage === "number" ? raw.maxPage : null;
            const nextToken = raw && raw.next != null ? String(raw.next) : null;
            const hasMore = Boolean(nextToken || (maxPage !== null && page < maxPage));
            return { sections: sections, comics: flatComics, hasMore: hasMore, maxPage: maxPage, next: nextToken };
          }
          // multiPageComicList default
          const comics = Array.isArray(raw)
            ? raw.slice(0, 200)
            : (raw && Array.isArray(raw.comics) ? raw.comics.slice(0, 200) : []);
          const maxPage = raw && typeof raw.maxPage === "number" ? raw.maxPage : null;
          const nextToken = raw && raw.next != null ? String(raw.next) : null;
          const hasMore = Boolean(
            nextToken ||
            (typeof def.load === "function" && maxPage !== null && page < maxPage)
          );
          return { sections: [], comics: comics, hasMore: hasMore, maxPage: maxPage, next: nextToken };
        }

        if (tabId.indexOf("discover:") === 0) {
          const key = tabId.slice(9);
          const nativeDiscover = src.discover;
          let raw = null;
          if (typeof nativeDiscover === "function") {
            raw = await nativeDiscover(page, filters, nextCursor);
          } else if (nativeDiscover && typeof nativeDiscover === "object") {
            const list = Array.isArray(nativeDiscover.tabs)
              ? nativeDiscover.tabs
              : (Array.isArray(nativeDiscover.sections) ? nativeDiscover.sections : null);
            let target = nativeDiscover;
            if (list) {
              target = null;
              for (let i = 0; i < list.length; i++) {
                const candidate = list[i];
                if (!candidate || typeof candidate !== "object") continue;
                if (String(candidate.id || i).trim() === key) {
                  target = candidate;
                  break;
                }
              }
              if (!target) throw new Error("Discover tab not found: " + tabId);
            }
            if (typeof target.load === "function") {
              raw = await target.load(page, filters);
            } else if (typeof target.loadNext === "function") {
              raw = await target.loadNext(nextCursor, filters);
            } else {
              throw new Error("Discover tab has no load function: " + tabId);
            }
          } else {
            throw new Error("Plugin does not implement discover");
          }

          if (Array.isArray(raw)) {
            if (raw.length > 0 && raw[0] && typeof raw[0] === "object" && (Array.isArray(raw[0].comics) || Array.isArray(raw[0].items))) {
              const sections = [];
              for (let i = 0; i < raw.length && sections.length < 64; i++) {
                const s = normalizeSection(raw[i], i);
                if (s && s.comics.length > 0) sections.push(s);
              }
              return { sections: sections, comics: [], hasMore: false, maxPage: 1, next: null };
            }
            return { sections: [], comics: raw.slice(0, 200), hasMore: false, maxPage: 1, next: null };
          }
          if (raw && typeof raw === "object") {
            const sections = [];
            if (Array.isArray(raw.sections)) {
              for (let i = 0; i < raw.sections.length && sections.length < 64; i++) {
                const s = normalizeSection(raw.sections[i], i);
                if (s && s.comics.length > 0) sections.push(s);
              }
            }
            const comics = Array.isArray(raw.comics)
              ? raw.comics.slice(0, 200)
              : (Array.isArray(raw.items) ? raw.items.slice(0, 200) : []);
            const maxPage = typeof raw.maxPage === "number" ? raw.maxPage : null;
            const rawNext = raw.next !== undefined && raw.next !== null ? raw.next : raw.nextCursor;
            const nextToken = rawNext !== undefined && rawNext !== null && String(rawNext).length > 0 ? String(rawNext) : null;
            const hasMore = typeof raw.hasMore === "boolean"
              ? raw.hasMore
              : Boolean(nextToken || (maxPage !== null && page < maxPage));
            return { sections: sections, comics: comics, hasMore: hasMore, maxPage: maxPage, next: nextToken };
          }
          return { sections: [], comics: [], hasMore: false, maxPage: 1, next: null };
        }
        throw new Error("Invalid discover tabId: " + tabId);
      };
    }
    if (method === "categoryLoad") {
      return async function (args) {
        if (!src.categoryComics || typeof src.categoryComics.load !== "function") {
          throw new Error("Plugin does not implement categoryComics.load");
        }
        const category = String(args.category || "");
        const param = args.param === undefined || args.param === null ? null : String(args.param);
        const options = Array.isArray(args.options) ? args.options.map(String) : [];
        const page = Number(args.page || 1);
        const raw = await src.categoryComics.load(category, param, options, page);
        const comics = Array.isArray(raw)
          ? raw.slice(0, 200)
          : (raw && Array.isArray(raw.comics) ? raw.comics.slice(0, 200) : []);
        const maxPage = raw && typeof raw.maxPage === "number" ? raw.maxPage : null;
        const nextToken = raw && raw.next != null ? String(raw.next) : null;
        return {
          comics: comics,
          maxPage: maxPage,
          next: nextToken,
        };
      };
    }
    if (method === "rankingLoad") {
      return async function (args) {
        if (
          !src.categoryComics ||
          !src.categoryComics.ranking ||
          typeof src.categoryComics.ranking.load !== "function"
        ) {
          throw new Error("Plugin does not implement categoryComics.ranking.load");
        }
        const option = String(args.option || "");
        const page = Number(args.page || 1);
        const raw = await src.categoryComics.ranking.load(option, page);
        const comics = Array.isArray(raw)
          ? raw.slice(0, 200)
          : (raw && Array.isArray(raw.comics) ? raw.comics.slice(0, 200) : []);
        const maxPage = raw && typeof raw.maxPage === "number" ? raw.maxPage : null;
        const nextToken = raw && raw.next != null ? String(raw.next) : null;
        return {
          comics: comics,
          maxPage: maxPage,
          next: nextToken,
        };
      };
    }
    if (method === "accountLogin") {
      return async function (args) {
        if (!src.account || typeof src.account.login !== "function") {
          throw new Error("Plugin does not implement account.login");
        }
        const pwd = String(args.pwd || "");
        let res;
        try {
          res = await src.account.login(String(args.account || ""), pwd);
        } catch (err) {
          const msg = err && err.message ? err.message : String(err || "登录失败");
          throw new Error(__redactAccountSecrets(msg, [pwd]));
        }
        if (res === false) {
          throw new Error("登录失败，请检查账号或密码");
        }
        return true;
      };
    }
    if (method === "accountLoginWithCookies") {
      return async function (args) {
        if (
          !src.account ||
          !src.account.loginWithCookies ||
          typeof src.account.loginWithCookies.validate !== "function"
        ) {
          throw new Error("Plugin does not implement account.loginWithCookies.validate");
        }
        const values = Array.isArray(args.values)
          ? args.values.map(function (v) { return String(v == null ? "" : v); })
          : [];
        let ok;
        try {
          ok = await src.account.loginWithCookies.validate(values);
        } catch (err) {
          const msg = err && err.message ? err.message : String(err || "Cookie 校验失败");
          throw new Error(__redactAccountSecrets(msg, values));
        }
        return Boolean(ok);
      };
    }
    if (method === "accountWebviewCheckStatus") {
      return async function (args) {
        if (
          !src.account ||
          !src.account.loginWithWebview ||
          typeof src.account.loginWithWebview.checkStatus !== "function"
        ) {
          return false;
        }
        const ok = await src.account.loginWithWebview.checkStatus(
          String(args.url || ""),
          String(args.title || "")
        );
        return Boolean(ok);
      };
    }
    if (method === "accountWebviewOnSuccess") {
      return async function () {
        if (
          src.account &&
          src.account.loginWithWebview &&
          typeof src.account.loginWithWebview.onLoginSuccess === "function"
        ) {
          await src.account.loginWithWebview.onLoginSuccess();
        }
        return true;
      };
    }
    if (method === "accountLogout") {
      return async function () {
        if (src.account && typeof src.account.logout === "function") {
          await src.account.logout();
        }
        return true;
      };
    }
    if (typeof src[method] === "function") {
      return function (args) { return src[method](args); };
    }
    throw new Error("Unsupported plugin method: " + method);
  }

  function __formatError(err) {
    // CONSTRAINT: QuickJS Error.stack omits Error.message; prepend message explicitly.
    if (err == null) return "Unknown JS error";
    const msg =
      err && typeof err === "object" && err.message != null
        ? String(err.message)
        : String(err);
    const stack =
      err && typeof err === "object" && err.stack
        ? String(err.stack).trim()
        : "";
    if (!stack) return msg;
    if (msg && (stack.indexOf(msg) === 0 || stack.indexOf(": " + msg) >= 0)) {
      return stack;
    }
    return msg ? msg + "\n" + stack : stack;
  }

  function __normalizeForJson(val, depth, seen) {
    if (val === null || val === undefined) return null;
    if (depth > 32) return null;
    const t = typeof val;
    if (t === "string" || t === "number" || t === "boolean") return val;
    if (t === "object") {
      if (val instanceof Date) return val.toISOString();
      if (val instanceof Error) return { message: __formatError(val) };
      if (val instanceof ArrayBuffer || ArrayBuffer.isView(val)) {
        return __native_b64_encode(__toBytesInput(val));
      }
      const visited = seen || new WeakSet();
      if (visited.has(val)) return null;
      visited.add(val);
      if (val instanceof Map) {
        const entries = [];
        val.forEach(function (v, k) {
          entries.push([String(k), __normalizeForJson(v, depth + 1, visited)]);
        });
        visited.delete(val);
        return { __gamanga_map__: entries };
      }
      if (val instanceof Set) {
        const arr = [];
        val.forEach(function (v) {
          arr.push(__normalizeForJson(v, depth + 1, visited));
        });
        visited.delete(val);
        return arr;
      }
      if (Array.isArray(val)) {
        const outArr = val.map(function (item) {
          return __normalizeForJson(item, depth + 1, visited);
        });
        visited.delete(val);
        return outArr;
      }
      const out = {};
      const keys = Object.keys(val);
      for (let i = 0; i < keys.length; i++) {
        const k = keys[i];
        const v = val[k];
        if (v !== undefined && typeof v !== "function") {
          out[k] = __normalizeForJson(v, depth + 1, visited);
        }
      }
      visited.delete(val);
      return out;
    }
    return String(val);
  }

  global.__gamanga_img_resp_state = { done: false, ok: false, value: null, error: null };

  global.__gamanga_invoke_image_on_response_bin = function (callbackId, inputBuffer) {
    global.__gamanga_img_resp_state = { done: false, ok: false, value: null, error: null };
    try {
      const cbId = String(callbackId || "");
      const fn = __imageCallbacks.get(cbId);
      if (typeof fn !== "function") {
        throw new Error("Image onResponse callback expired: " + cbId);
      }
      const ab = inputBuffer instanceof ArrayBuffer
        ? inputBuffer
        : (ArrayBuffer.isView(inputBuffer)
            ? (inputBuffer.byteOffset === 0 && inputBuffer.byteLength === inputBuffer.buffer.byteLength
                ? inputBuffer.buffer
                : inputBuffer.buffer.slice(inputBuffer.byteOffset, inputBuffer.byteOffset + inputBuffer.byteLength))
            : new ArrayBuffer(0));
      Promise.resolve(fn(ab)).then(
        function (resolved) {
          if (resolved instanceof ArrayBuffer || ArrayBuffer.isView(resolved)) {
            global.__gamanga_img_resp_state = { done: true, ok: true, value: resolved, error: null };
          } else {
            global.__gamanga_img_resp_state = {
              done: true,
              ok: false,
              value: null,
              error: "onResponse must return ArrayBuffer or TypedArray",
            };
          }
        },
        function (err) {
          global.__gamanga_img_resp_state = {
            done: true,
            ok: false,
            value: null,
            error: __formatError(err),
          };
        }
      );
    } catch (err) {
      global.__gamanga_img_resp_state = {
        done: true,
        ok: false,
        value: null,
        error: __formatError(err),
      };
    }
  };

  global.__gamanga_call_start = function (callId, method, argsJson) {
    __activeCallId = callId;
    const src = global.__gamangaActiveSource;
    if (!src) {
      __callResults[callId] = { done: true, ok: false, error: "No ComicSource loaded" };
      return;
    }
    __callResults[callId] = { done: false, ok: false, value: null, error: null };
    try {
      let args = {};
      if (argsJson && argsJson.length > 0) {
        args = JSON.parse(argsJson);
      }
      if (args && typeof args === "object" && args.__kv && typeof args.__kv === "object") {
        const nextCache = Object.assign(Object.create(null), args.__kv);
        // CONSTRAINT: Preserve pending load-time KV mutations not yet flushed to host storage.
        for (let i = 0; i < __kvOps.length; i++) {
          const op = __kvOps[i];
          if (op.op === "set") {
            nextCache[op.key] = op.value;
          } else if (op.op === "delete") {
            delete nextCache[op.key];
          }
        }
        __kvCache = nextCache;
        delete args.__kv;
      }
      const fn = __resolveMethod(src, method);
      Promise.resolve(fn(args)).then(
        function (val) {
          __callResults[callId] = { done: true, ok: true, value: val === undefined ? null : val };
        },
        function (err) {
          __callResults[callId] = {
            done: true,
            ok: false,
            error: __formatError(err),
          };
        }
      );
    } catch (err) {
      __callResults[callId] = {
        done: true,
        ok: false,
        error: __formatError(err),
      };
    }
  };

  global.__gamanga_poll_call = function (callId) {
    const state = __callResults[callId];
    if (!state) {
      return JSON.stringify({ ok: false, status: "error", call_id: callId, error: "Unknown callId" });
    }
    if (!state.done) {
      return "";
    }
    delete __callResults[callId];
    const logs = __logs.splice(0, __logs.length);
    const kvOps = __kvOps.splice(0, __kvOps.length);
    const cookieOps = __cookieOps.splice(0, __cookieOps.length);
    const uiMessages = __uiMessages.splice(0, __uiMessages.length);
    try {
      if (state.ok) {
        return JSON.stringify({
          ok: true,
          status: "done",
          call_id: callId,
          result: state.value === undefined ? null : __normalizeForJson(state.value, 0),
          logs: logs,
          kvOps: kvOps,
          cookieOps: cookieOps,
          uiMessages: uiMessages,
        });
      }
      return JSON.stringify({
        ok: false,
        status: "error",
        call_id: callId,
        error: state.error || "Unknown JS error",
        logs: logs,
        kvOps: kvOps,
        cookieOps: cookieOps,
        uiMessages: uiMessages,
      });
    } catch (e) {
      return JSON.stringify({
        ok: false,
        status: "error",
        call_id: callId,
        error: "Plugin result is not JSON-serializable: " + String(e),
        logs: logs,
        kvOps: kvOps,
        cookieOps: cookieOps,
        uiMessages: uiMessages,
      });
    }
  };
})(globalThis);
