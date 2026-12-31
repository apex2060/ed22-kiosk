/*
 * navigator.bluetooth shim backed by window.kiosk.ble.
 * Injected at document start into trusted ed22.org pages when native Web Bluetooth is absent.
 */
(function () {
  'use strict';
  if (typeof window === 'undefined' || !window.kiosk || !window.kiosk.ble) return;
  if (typeof navigator !== 'undefined' && navigator.bluetooth) return;

  var kiosk = window.kiosk;
  var ble = kiosk.ble;

  var STANDARD_SERVICES = {
    generic_access: 0x1800,
    generic_attribute: 0x1801,
    device_information: 0x180a,
    heart_rate: 0x180d,
    battery_service: 0x180f,
    environmental_sensing: 0x181a,
    cycling_speed_and_cadence: 0x1816,
    cycling_power: 0x1818,
    human_interface_device: 0x1812
  };

  var STANDARD_CHARACTERISTICS = {
    'gap.device_name': 0x2a00,
    'gap.appearance': 0x2a01,
    battery_level: 0x2a19,
    heart_rate_measurement: 0x2a37,
    body_sensor_location: 0x2a38,
    manufacturer_name_string: 0x2a29,
    model_number_string: 0x2a24,
    serial_number_string: 0x2a25,
    firmware_revision_string: 0x2a26,
    hardware_revision_string: 0x2a27,
    software_revision_string: 0x2a28
  };

  var STANDARD_DESCRIPTORS = {
    'gatt.characteristic_extended_properties': 0x2900,
    'gatt.characteristic_user_description': 0x2901,
    'gatt.client_characteristic_configuration': 0x2902,
    'gatt.server_characteristic_configuration': 0x2903
  };

  function domError(msg, name) {
    try {
      return new DOMException(msg, name);
    } catch (e) {
      var err = new Error(msg);
      err.name = name;
      return err;
    }
  }

  function canonicalUUID(alias) {
    if (typeof alias === 'number' && Number.isInteger(alias) && alias >= 0 && alias <= 0xffffffff) {
      return alias.toString(16).padStart(8, '0') + '-0000-1000-8000-00805f9b34fb';
    }
    if (typeof alias === 'string') {
      var s = alias.trim().toLowerCase();
      if (/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(s)) return s;
      var hex = s.indexOf('0x') === 0 ? s.slice(2) : s;
      if (/^[0-9a-f]{4}$|^[0-9a-f]{8}$/.test(hex)) {
        return hex.padStart(8, '0') + '-0000-1000-8000-00805f9b34fb';
      }
    }
    throw new TypeError('Invalid Bluetooth UUID: ' + alias);
  }

  function resolveUUID(name, table) {
    if (typeof name === 'string' && Object.prototype.hasOwnProperty.call(table, name)) {
      return canonicalUUID(table[name]);
    }
    return canonicalUUID(name);
  }

  var BluetoothUUIDObj = {
    canonicalUUID: canonicalUUID,
    getService: function (name) { return resolveUUID(name, STANDARD_SERVICES); },
    getCharacteristic: function (name) { return resolveUUID(name, STANDARD_CHARACTERISTICS); },
    getDescriptor: function (name) { return resolveUUID(name, STANDARD_DESCRIPTORS); }
  };

  if (typeof window.BluetoothUUID === 'undefined') {
    window.BluetoothUUID = BluetoothUUIDObj;
  }

  function toByteArray(value) {
    if (value instanceof ArrayBuffer) {
      return Array.from(new Uint8Array(value));
    }
    if (ArrayBuffer.isView(value)) {
      return Array.from(new Uint8Array(value.buffer, value.byteOffset, value.byteLength));
    }
    throw new TypeError('Value must be an ArrayBuffer or ArrayBufferView');
  }

  function toDataView(bytes) {
    var u8 = new Uint8Array(bytes || []);
    return new DataView(u8.buffer, u8.byteOffset, u8.byteLength);
  }

  function makeEvent(type) {
    if (typeof Event === 'function') return new Event(type);
    return { type: type, target: null, currentTarget: null };
  }

  var BaseTarget = typeof EventTarget === 'function' ? EventTarget : function () {};

  class BluetoothRemoteGATTCharacteristic extends BaseTarget {
    constructor(service, uuid, properties) {
      super();
      this.service = service;
      this.uuid = uuid;
      this.properties = Object.assign({
        broadcast: false,
        read: false,
        writeWithoutResponse: false,
        write: false,
        notify: false,
        indicate: false,
        authenticatedSignedWrites: false,
        reliableWrite: false,
        writableAuxiliaries: false
      }, properties || {});
      this.value = null;
      this._onvaluechanged = null;
    }

    get oncharacteristicvaluechanged() { return this._onvaluechanged; }
    set oncharacteristicvaluechanged(fn) {
      if (this._onvaluechanged) this.removeEventListener('characteristicvaluechanged', this._onvaluechanged);
      this._onvaluechanged = typeof fn === 'function' ? fn : null;
      if (this._onvaluechanged) this.addEventListener('characteristicvaluechanged', this._onvaluechanged);
    }

    async readValue() {
      if (!this.service.device.gatt.connected) {
        throw domError('GATT Server is disconnected. Cannot retrieve value.', 'NetworkError');
      }
      var res = await ble.read({
        deviceId: this.service.device.id,
        service: this.service.uuid,
        characteristic: this.uuid
      });
      this.value = toDataView(res && res.data);
      return this.value;
    }

    async writeValue(value) {
      var withResponse = !!(this.properties.write || !this.properties.writeWithoutResponse);
      return withResponse ? this.writeValueWithResponse(value) : this.writeValueWithoutResponse(value);
    }

    async writeValueWithResponse(value) {
      if (!this.service.device.gatt.connected) {
        throw domError('GATT Server is disconnected. Cannot write value.', 'NetworkError');
      }
      await ble.write({
        deviceId: this.service.device.id,
        service: this.service.uuid,
        characteristic: this.uuid,
        data: toByteArray(value),
        withResponse: true
      });
    }

    async writeValueWithoutResponse(value) {
      if (!this.service.device.gatt.connected) {
        throw domError('GATT Server is disconnected. Cannot write value.', 'NetworkError');
      }
      await ble.write({
        deviceId: this.service.device.id,
        service: this.service.uuid,
        characteristic: this.uuid,
        data: toByteArray(value),
        withResponse: false
      });
    }

    async startNotifications() {
      if (!this.service.device.gatt.connected) {
        throw domError('GATT Server is disconnected. Cannot start notifications.', 'NetworkError');
      }
      await ble.subscribe({
        deviceId: this.service.device.id,
        service: this.service.uuid,
        characteristic: this.uuid
      });
      return this;
    }

    async stopNotifications() {
      if (!this.service.device.gatt.connected) {
        throw domError('GATT Server is disconnected. Cannot stop notifications.', 'NetworkError');
      }
      await ble.unsubscribe({
        deviceId: this.service.device.id,
        service: this.service.uuid,
        characteristic: this.uuid
      });
      return this;
    }
  }

  class BluetoothRemoteGATTService {
    constructor(device, uuid, chars) {
      this.device = device;
      this.uuid = uuid;
      this.isPrimary = true;
      this._chars = new Map();
      (chars || []).forEach((c) => {
        var cu = canonicalUUID(c.uuid);
        this._chars.set(cu, new BluetoothRemoteGATTCharacteristic(this, cu, c.properties));
      });
    }

    async getCharacteristic(characteristic) {
      if (!this.device.gatt.connected) {
        throw domError('GATT Server is disconnected.', 'NetworkError');
      }
      var uuid = BluetoothUUIDObj.getCharacteristic(characteristic);
      var ch = this._chars.get(uuid);
      if (!ch) throw domError('No Characteristics matching UUID ' + uuid + ' found in Service ' + this.uuid + '.', 'NotFoundError');
      return ch;
    }

    async getCharacteristics(characteristic) {
      if (!this.device.gatt.connected) {
        throw domError('GATT Server is disconnected.', 'NetworkError');
      }
      if (characteristic !== undefined) {
        var uuid = BluetoothUUIDObj.getCharacteristic(characteristic);
        var ch = this._chars.get(uuid);
        if (!ch) throw domError('No Characteristics matching UUID ' + uuid + ' found in Service ' + this.uuid + '.', 'NotFoundError');
        return [ch];
      }
      return Array.from(this._chars.values());
    }
  }

  class BluetoothRemoteGATTServer {
    constructor(device) {
      this.device = device;
      this.connected = false;
      this._services = new Map();
    }

    async connect() {
      var res = await ble.open({ deviceId: this.device.id });
      if (res && res.name && !this.device.name) {
        this.device.name = res.name;
      }
      this._services.clear();
      ((res && res.services) || []).forEach((s) => {
        var su = canonicalUUID(s.uuid);
        this._services.set(su, new BluetoothRemoteGATTService(this.device, su, s.characteristics));
      });
      this.connected = true;
      return this;
    }

    disconnect() {
      if (!this.connected) return;
      this.connected = false;
      this._services.clear();
      ble.close({ deviceId: this.device.id }).catch(function () {});
      this.device.dispatchEvent(makeEvent('gattserverdisconnected'));
    }

    async getPrimaryService(service) {
      if (!this.connected) {
        throw domError('GATT Server is disconnected. Cannot retrieve services.', 'NetworkError');
      }
      var uuid = BluetoothUUIDObj.getService(service);
      var svc = this._services.get(uuid);
      if (!svc) throw domError('No Services matching UUID ' + uuid + ' found in Device.', 'NotFoundError');
      return svc;
    }

    async getPrimaryServices(service) {
      if (!this.connected) {
        throw domError('GATT Server is disconnected. Cannot retrieve services.', 'NetworkError');
      }
      if (service !== undefined) {
        var uuid = BluetoothUUIDObj.getService(service);
        var svc = this._services.get(uuid);
        if (!svc) throw domError('No Services matching UUID ' + uuid + ' found in Device.', 'NotFoundError');
        return [svc];
      }
      return Array.from(this._services.values());
    }
  }

  class BluetoothDevice extends BaseTarget {
    constructor(id, name) {
      super();
      this.id = id;
      this.name = name || null;
      this.gatt = new BluetoothRemoteGATTServer(this);
      this._ondisconnected = null;
    }

    get ongattserverdisconnected() { return this._ondisconnected; }
    set ongattserverdisconnected(fn) {
      if (this._ondisconnected) this.removeEventListener('gattserverdisconnected', this._ondisconnected);
      this._ondisconnected = typeof fn === 'function' ? fn : null;
      if (this._ondisconnected) this.addEventListener('gattserverdisconnected', this._ondisconnected);
    }
  }

  var devicesById = new Map();

  function getOrCreateDevice(id, name) {
    var d = devicesById.get(id);
    if (!d) {
      d = new BluetoothDevice(id, name);
      devicesById.set(id, d);
    } else if (name && !d.name) {
      d.name = name;
    }
    return d;
  }

  kiosk.on('ble', function (msg) {
    if (!msg || !msg.deviceId) return;
    var d = devicesById.get(msg.deviceId);
    if (!d || !d.gatt.connected) return;
    var svc = d.gatt._services.get(canonicalUUID(msg.service));
    if (!svc) return;
    var ch = svc._chars.get(canonicalUUID(msg.characteristic));
    if (!ch) return;
    ch.value = toDataView(msg.data);
    ch.dispatchEvent(makeEvent('characteristicvaluechanged'));
  });

  kiosk.on('bleClose', function (msg) {
    var id = msg && msg.deviceId;
    var d = id ? devicesById.get(id) : null;
    if (!d || !d.gatt.connected) return;
    d.gatt.connected = false;
    d.gatt._services.clear();
    d.dispatchEvent(makeEvent('gattserverdisconnected'));
  });

  function normalizeRequestOptions(options) {
    if (!options || typeof options !== 'object') {
      throw new TypeError("Failed to execute 'requestDevice' on 'Bluetooth': 1 argument required.");
    }
    var hasFilters = Array.isArray(options.filters);
    var acceptAll = !!options.acceptAllDevices;
    if (acceptAll && hasFilters) {
      throw new TypeError('Cannot specify both acceptAllDevices and filters.');
    }
    if (!acceptAll && (!hasFilters || options.filters.length === 0)) {
      throw new TypeError('Either filters (non-empty) or acceptAllDevices: true is required.');
    }
    if (acceptAll) return { acceptAllDevices: true };
    var filters = options.filters.map(function (f) {
      if (!f || typeof f !== 'object') throw new TypeError('Filter must be an object.');
      var out = {};
      if (f.name !== undefined) out.name = String(f.name);
      if (f.namePrefix !== undefined) out.namePrefix = String(f.namePrefix);
      if (Array.isArray(f.services)) out.services = f.services.map(BluetoothUUIDObj.getService);
      if (out.name === undefined && out.namePrefix === undefined && (!out.services || out.services.length === 0)) {
        throw new TypeError('Filter must specify at least one of name, namePrefix, or services.');
      }
      return out;
    });
    return { filters: filters };
  }

  function showChooser(scanOpts) {
    return new Promise(function (resolve, reject) {
      var found = new Map();
      var done = false;
      var host = document.createElement('div');
      host.setAttribute('data-ed22-ble-chooser', '1');
      host.style.cssText = 'position:fixed;inset:0;z-index:2147483647;';
      var root = host.attachShadow ? host.attachShadow({ mode: 'open' }) : host;

      var style = document.createElement('style');
      style.textContent = [
        '.bg{position:fixed;inset:0;background:rgba(15,23,42,.55);display:flex;align-items:center;justify-content:center;padding:16px;font-family:system-ui,-apple-system,sans-serif;}',
        '.card{background:#fff;color:#0f172a;border-radius:14px;width:100%;max-width:380px;max-height:80vh;display:flex;flex-direction:column;box-shadow:0 20px 50px rgba(0,0,0,.3);overflow:hidden;}',
        '.hdr{padding:16px 18px 12px;border-bottom:1px solid #e2e8f0;display:flex;align-items:center;justify-content:space-between;gap:8px;}',
        '.title{font-size:16px;font-weight:600;margin:0;}',
        '.sub{font-size:12px;color:#64748b;}',
        '.list{flex:1;overflow-y:auto;padding:8px;min-height:120px;}',
        '.empty{padding:28px 12px;text-align:center;color:#64748b;font-size:14px;}',
        '.item{width:100%;text-align:left;background:#f8fafc;border:1px solid #e2e8f0;border-radius:10px;padding:11px 13px;margin-bottom:8px;cursor:pointer;display:flex;align-items:center;justify-content:space-between;gap:10px;color:#0f172a;font:inherit;}',
        '.item:hover,.item:focus{background:#eff6ff;border-color:#3b82f6;outline:none;}',
        '.name{font-weight:600;font-size:14px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;}',
        '.meta{font-size:11px;color:#64748b;font-family:ui-monospace,monospace;}',
        '.rssi{font-size:12px;color:#475569;white-space:nowrap;}',
        '.ftr{padding:10px 16px 14px;border-top:1px solid #e2e8f0;display:flex;justify-content:flex-end;}',
        '.cancel{background:#f1f5f9;border:1px solid #cbd5e1;color:#0f172a;border-radius:8px;padding:8px 16px;font-size:14px;font-weight:500;cursor:pointer;}',
        '.cancel:hover{background:#e2e8f0;}'
      ].join('');

      var bg = document.createElement('div');
      bg.className = 'bg';
      var card = document.createElement('div');
      card.className = 'card';
      card.setAttribute('role', 'dialog');
      card.setAttribute('aria-modal', 'true');
      card.setAttribute('aria-label', 'Pair Bluetooth Device');

      var hdr = document.createElement('div');
      hdr.className = 'hdr';
      var title = document.createElement('h2');
      title.className = 'title';
      title.textContent = 'Pair Bluetooth Device';
      var sub = document.createElement('span');
      sub.className = 'sub';
      sub.textContent = 'Scanning...';
      hdr.appendChild(title);
      hdr.appendChild(sub);

      var listEl = document.createElement('div');
      listEl.className = 'list';
      var emptyEl = document.createElement('div');
      emptyEl.className = 'empty';
      emptyEl.textContent = 'Searching for nearby Bluetooth devices...';
      listEl.appendChild(emptyEl);

      var ftr = document.createElement('div');
      ftr.className = 'ftr';
      var cancelBtn = document.createElement('button');
      cancelBtn.type = 'button';
      cancelBtn.className = 'cancel';
      cancelBtn.textContent = 'Cancel';
      ftr.appendChild(cancelBtn);

      card.appendChild(hdr);
      card.appendChild(listEl);
      card.appendChild(ftr);
      bg.appendChild(card);
      root.appendChild(style);
      root.appendChild(bg);

      function cleanup() {
        kiosk.off('bleScan', onScan);
        document.removeEventListener('keydown', onKey);
        ble.stopScan().catch(function () {});
        if (host.parentNode) host.parentNode.removeChild(host);
      }

      function finishCancel(err) {
        if (done) return;
        done = true;
        cleanup();
        reject(err || domError('User cancelled the requestDevice() chooser.', 'NotFoundError'));
      }

      function finishSelect(entry) {
        if (done) return;
        done = true;
        cleanup();
        resolve(getOrCreateDevice(entry.id, entry.name));
      }

      function render() {
        listEl.innerHTML = '';
        if (found.size === 0) {
          listEl.appendChild(emptyEl);
          return;
        }
        var items = Array.from(found.values()).sort(function (a, b) {
          return (b.rssi || -999) - (a.rssi || -999);
        });
        items.forEach(function (entry) {
          var btn = document.createElement('button');
          btn.type = 'button';
          btn.className = 'item';
          btn.setAttribute('data-device-id', entry.id);
          var left = document.createElement('div');
          left.style.minWidth = '0';
          var nm = document.createElement('div');
          nm.className = 'name';
          nm.textContent = entry.name || 'Unnamed device';
          var meta = document.createElement('div');
          meta.className = 'meta';
          meta.textContent = entry.id;
          left.appendChild(nm);
          left.appendChild(meta);
          var rssi = document.createElement('span');
          rssi.className = 'rssi';
          rssi.textContent = entry.rssi != null ? (entry.rssi + ' dBm') : '';
          btn.appendChild(left);
          btn.appendChild(rssi);
          btn.addEventListener('click', function () { finishSelect(entry); });
          listEl.appendChild(btn);
        });
      }

      function onScan(dev) {
        if (done || !dev || !dev.id) return;
        var prev = found.get(dev.id);
        found.set(dev.id, {
          id: dev.id,
          name: dev.name || (prev && prev.name) || null,
          rssi: dev.rssi != null ? dev.rssi : (prev ? prev.rssi : null),
          services: dev.services || (prev && prev.services) || []
        });
        render();
      }

      function onKey(e) {
        if (e.key === 'Escape') finishCancel();
      }

      cancelBtn.addEventListener('click', function () { finishCancel(); });
      bg.addEventListener('click', function (e) { if (e.target === bg) finishCancel(); });
      document.addEventListener('keydown', onKey);
      kiosk.on('bleScan', onScan);

      (document.body || document.documentElement).appendChild(host);

      ble.startScan(Object.assign({ timeoutMs: 60000 }, scanOpts)).catch(function (err) {
        finishCancel(domError((err && err.message) || 'Bluetooth scan failed', 'NotAllowedError'));
      });
    });
  }

  var bluetooth = {
    getAvailability: function () {
      return ble.available().then(function (ok) { return !!ok; }).catch(function () { return false; });
    },
    getDevices: function () {
      return ble.getDevices().then(function (list) {
        return (list || []).map(function (d) { return getOrCreateDevice(d.id, d.name); });
      });
    },
    requestDevice: function (options) {
      var scanOpts;
      try {
        scanOpts = normalizeRequestOptions(options);
      } catch (e) {
        return Promise.reject(e);
      }
      return showChooser(scanOpts);
    }
  };

  Object.defineProperty(navigator, 'bluetooth', {
    value: bluetooth,
    configurable: true,
    enumerable: true
  });
})();
