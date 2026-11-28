/*!
 * compat-polyfills.js —— 老内核兜底（本文件由 android/tools 维护，页面里必须最先加载）
 *
 * 为什么需要它：app 的 JS 是面向现代浏览器编译的，用到了 Chrome 85~110 才有的运行时 API。
 * 安卓老机型自带的 System WebView 可能只到 Chrome 83（实测机型：Android 11 + System WebView Chrome 83），语法层可以靠
 * downgrade_js.py 降级，但 Object.hasOwn / Array.at / String.replaceAll 这类 API 缺失会直接
 * TypeError，于是页面白屏。这里把常见缺失 API 按规范补齐；新内核上全部是空操作。
 *
 * 约定：只用 ES5 语法写（老内核也能解析），不依赖任何外部文件。
 */
(function (global) {
  'use strict';

  var defineProp = function (obj, name, value) {
    try {
      Object.defineProperty(obj, name, {
        value: value,
        writable: true,
        enumerable: false,
        configurable: true
      });
    } catch (e) {
      obj[name] = value;
    }
  };

  /* ---------------------------------------------------------------- Object */
  if (!Object.hasOwn) {
    defineProp(Object, 'hasOwn', function hasOwn(obj, key) {
      if (obj === null || obj === undefined) {
        throw new TypeError('Cannot convert undefined or null to object');
      }
      return Object.prototype.hasOwnProperty.call(Object(obj), key);
    });
  }

  if (!Object.groupBy) {
    defineProp(Object, 'groupBy', function groupBy(items, callback) {
      var out = Object.create(null);
      var i = 0;
      var list = Array.prototype.slice.call(items);
      for (; i < list.length; i++) {
        var key = callback(list[i], i);
        (out[key] || (out[key] = [])).push(list[i]);
      }
      return out;
    });
  }

  /* ---------------------------------------------------------------- Array */
  var atImpl = function at(index) {
    var len = this.length >>> 0;
    var k = Math.trunc(Number(index)) || 0;
    if (k < 0) k += len;
    return k >= 0 && k < len ? this[k] : undefined;
  };
  ['', 'String', 'Uint8Array', 'Uint8ClampedArray', 'Int8Array', 'Uint16Array',
    'Int16Array', 'Uint32Array', 'Int32Array', 'Float32Array', 'Float64Array',
    'BigInt64Array', 'BigUint64Array'].forEach(function (name) {
    var proto = name === '' ? Array.prototype : global[name] && global[name].prototype;
    if (proto && !proto.at) defineProp(proto, 'at', atImpl);
  });

  if (!Array.prototype.findLast) {
    defineProp(Array.prototype, 'findLast', function findLast(fn, thisArg) {
      for (var i = this.length - 1; i >= 0; i--) {
        if (fn.call(thisArg, this[i], i, this)) return this[i];
      }
      return undefined;
    });
  }
  if (!Array.prototype.findLastIndex) {
    defineProp(Array.prototype, 'findLastIndex', function findLastIndex(fn, thisArg) {
      for (var i = this.length - 1; i >= 0; i--) {
        if (fn.call(thisArg, this[i], i, this)) return i;
      }
      return -1;
    });
  }

  var copyMethod = function (name, reverse) {
    if (Array.prototype[name]) return;
    defineProp(Array.prototype, name, function () {
      var list = reverse ? Array.prototype.slice.call(this).reverse()
        : Array.prototype.slice.call(this);
      return list;
    });
  };
  copyMethod('toReversed', true);
  copyMethod('toSorted', false);
  if (!Array.prototype.toSpliced) {
    defineProp(Array.prototype, 'toSpliced', function toSpliced(start, deleteCount) {
      var list = Array.prototype.slice.call(this);
      var args = [start, deleteCount].concat(Array.prototype.slice.call(arguments, 2));
      Array.prototype.splice.apply(list, args);
      return list;
    });
  }
  if (!Array.prototype.with) {
    defineProp(Array.prototype, 'with', function withIt(index, value) {
      var list = Array.prototype.slice.call(this);
      var k = Math.trunc(Number(index)) || 0;
      if (k < 0) k += list.length;
      if (k < 0 || k >= list.length) throw new RangeError('Invalid index');
      list[k] = value;
      return list;
    });
  }

  /* --------------------------------------------------------------- String */
  if (!String.prototype.at) {
    defineProp(String.prototype, 'at', function at(index) {
      var str = String(this);
      var k = Math.trunc(Number(index)) || 0;
      if (k < 0) k += str.length;
      return k >= 0 && k < str.length ? str.charAt(k) : undefined;
    });
  }
  if (!String.prototype.replaceAll) {
    defineProp(String.prototype, 'replaceAll', function replaceAll(pattern, replacement) {
      var str = String(this);
      if (pattern instanceof RegExp) {
        if (!pattern.global) {
          throw new TypeError('replaceAll must be called with a global RegExp');
        }
        return str.replace(pattern, replacement);
      }
      var needle = String(pattern);
      if (needle === '') {
        // 空串：按规范在每个字符之间插一遍
        var out = '';
        for (var i = 0; i <= str.length; i++) {
          out += (i ? String(replacement) : '') + (i < str.length ? str.charAt(i) : '');
        }
        return String(replacement) + out;
      }
      return str.split(needle).join(String(replacement));
    });
  }

  /* -------------------------------------------------------------- Promise */
  if (!Promise.allSettled) {
    defineProp(Promise, 'allSettled', function allSettled(list) {
      return Promise.all(Array.prototype.map.call(list, function (item) {
        return Promise.resolve(item).then(function (value) {
          return { status: 'fulfilled', value: value };
        }, function (reason) {
          return { status: 'rejected', reason: reason };
        });
      }));
    });
  }
  if (!Promise.any) {
    defineProp(Promise, 'any', function any(list) {
      return new Promise(function (resolve, reject) {
        var errors = [];
        var pending = list.length;
        if (!pending) return reject(new RangeError('All promises were rejected'));
        Array.prototype.forEach.call(list, function (item, index) {
          Promise.resolve(item).then(resolve, function (err) {
            errors[index] = err;
            if (--pending === 0) reject(new RangeError('All promises were rejected'));
          });
        });
      });
    });
  }

  /* ------------------------------------------------------------- DOM/杂项 */
  if (global.Element && !Element.prototype.replaceChildren) {
    defineProp(Element.prototype, 'replaceChildren', function replaceChildren() {
      while (this.firstChild) this.removeChild(this.firstChild);
      for (var i = 0; i < arguments.length; i++) {
        var node = arguments[i];
        this.appendChild(node instanceof Node ? node : document.createTextNode(String(node)));
      }
    });
  }

  if (!global.WeakRef) {
    global.WeakRef = function WeakRefShim(target) {
      this._target = target;
    };
    global.WeakRef.prototype.deref = function () { return this._target; };
  }

  if (global.crypto && !global.crypto.randomUUID) {
    try {
      defineProp(global.crypto, 'randomUUID', function randomUUID() {
        var b = new Uint8Array(16);
        global.crypto.getRandomValues(b);
        b[6] = (b[6] & 0x0f) | 0x40;
        b[8] = (b[8] & 0x3f) | 0x80;
        var hex = [];
        for (var i = 0; i < 16; i++) hex.push((b[i] + 0x100).toString(16).slice(1));
        return hex.slice(0, 4).join('') + '-' + hex.slice(4, 6).join('') + '-' +
          hex.slice(6, 8).join('') + '-' + hex.slice(8, 10).join('') + '-' +
          hex.slice(10, 16).join('');
      });
    } catch (e) { /* 忽略 */ }
  }

  if (global.AbortSignal && !AbortSignal.timeout) {
    defineProp(AbortSignal, 'timeout', function timeout(ms) {
      var controller = new AbortController();
      setTimeout(function () {
        controller.abort(new DOMException('signal timed out', 'TimeoutError'));
      }, ms);
      return controller.signal;
    });
  }

  /* structuredClone：老内核没有，按常见数据结构做一份浅显但完整的深拷贝 */
  if (!global.structuredClone) {
    var cloneValue = function (value, seen) {
      if (value === null || typeof value !== 'object') {
        if (typeof value === 'function') {
          throw new DOMException('function could not be cloned', 'DataCloneError');
        }
        return value;
      }
      if (seen.has(value)) return seen.get(value);
      var out;
      if (value instanceof Date) return new Date(value.getTime());
      if (value instanceof RegExp) {
        out = new RegExp(value.source, value.flags);
        out.lastIndex = value.lastIndex;
        return out;
      }
      if (value instanceof ArrayBuffer) return value.slice(0);
      if (global.ArrayBuffer.isView(value)) {
        return new value.constructor(value.buffer.slice(0), value.byteOffset, value.length);
      }
      if (value instanceof Map) {
        out = new Map();
        seen.set(value, out);
        value.forEach(function (v, k) { out.set(cloneValue(k, seen), cloneValue(v, seen)); });
        return out;
      }
      if (value instanceof Set) {
        out = new Set();
        seen.set(value, out);
        value.forEach(function (v) { out.add(cloneValue(v, seen)); });
        return out;
      }
      if (value instanceof Blob) return value.slice(0, value.size, value.type);
      out = Array.isArray(value) ? [] : Object.create(Object.getPrototypeOf(value));
      seen.set(value, out);
      var keys = Object.keys(value);
      for (var i = 0; i < keys.length; i++) {
        var key = keys[i];
        var desc = Object.getOwnPropertyDescriptor(value, key);
        if (desc && desc.get) continue;
        defineProp(out, key, cloneValue(value[key], seen));
      }
      return out;
    };
    global.structuredClone = function structuredClone(value) {
      return cloneValue(value, new Map());
    };
  }
})(typeof window !== 'undefined' ? window : this);
