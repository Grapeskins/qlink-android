(function () {
  const STORAGE_TOKEN_KEY = 'qlink_mobile_token'
  const STORAGE_CONFIG_KEY = 'qlink_mobile_config'
  const STORAGE_SNAP_KEY = 'qlink_mobile_cached_snapshot'
  const STORAGE_AUTOCLIP_KEY = 'qlink_mobile_autoclip'

  let mobileToken = ''
  let nativeConfig = {
    baseUrl: '',
    lanUrl: '',
    vipUrl: '',
    token: '',
    certSha256: '',
    hostName: '',
    gateways: [],
    activeGatewayId: '',
    easytierConfig: null,
  }
  let activeBaseUrl = ''
  let lastSnapshot = null
  let allDevices = []
  let bootTrackerTimer = null
  let bootTrackState = null
  let hotUpdateChecked = false
  let autoClipEnabled = true
  let lastSyncedClipText = ''
  let autoClipBusy = false
  let refreshInFlight = false

  // --- Native Android Bridge (window.QLinkBridge) ---
  function isNativeApp() {
    try {
      return Boolean(window.QLinkBridge && typeof window.QLinkBridge.isNativeApp === 'function' && window.QLinkBridge.isNativeApp())
    } catch {
      return false
    }
  }

  let cbSeq = 1
  const pendingNativeCbs = new Map()

  window.__qlinkNativeCb = function (cbId, jsonStr) {
    const entry = pendingNativeCbs.get(cbId)
    if (!entry) return
    pendingNativeCbs.delete(cbId)
    clearTimeout(entry.timer)
    try {
      entry.resolve(JSON.parse(jsonStr || '{}'))
    } catch {
      entry.resolve({ ok: false, error: '原生桥接返回格式异常' })
    }
  }

  window.__qlinkUploadProgress = function (jsonStr) {
    try {
      const ev = JSON.parse(jsonStr || '{}')
      const wrap = document.getElementById('m-upload-progress-wrap')
      const txt = document.getElementById('m-upload-progress-text')
      const fill = document.getElementById('m-upload-progress-fill')
      if (!wrap || !txt || !fill) return
      wrap.style.display = 'block'
      const pct = Math.max(0, Math.min(100, Number(ev.pct || 0)))
      fill.style.width = `${pct}%`
      const idx = Number(ev.index || 0) + 1
      const total = Number(ev.total || 1)
      txt.textContent = `正在上传 (${idx}/${total}) ${ev.fileName || ''} (${pct}%)`
    } catch {}
  }

  function callNative(methodName, args = [], timeoutMs = 45000) {
    return new Promise((resolve, reject) => {
      if (!window.QLinkBridge || typeof window.QLinkBridge[methodName] !== 'function') {
        return reject(new Error(`原生接口不可用: ${methodName}`))
      }
      const cbId = `qcb_${Date.now()}_${cbSeq++}`
      const timer = setTimeout(() => {
        pendingNativeCbs.delete(cbId)
        reject(new Error(`原生调用超时: ${methodName}`))
      }, timeoutMs)
      pendingNativeCbs.set(cbId, { resolve, reject, timer })
      try {
        window.QLinkBridge[methodName](cbId, ...args)
      } catch (err) {
        pendingNativeCbs.delete(cbId)
        clearTimeout(timer)
        reject(err)
      }
    })
  }

  function escapeHtml(str) {
    return String(str ?? '')
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;')
      .replace(/'/g, '&#39;')
  }

  function formatBytes(b) {
    if (!b) return '0 B'
    if (b < 1024) return `${b} B`
    if (b < 1024 * 1024) return `${(b / 1024).toFixed(1)} KB`
    return `${(b / (1024 * 1024)).toFixed(2)} MB`
  }

  function showToast(msg, ms = 3200) {
    const el = document.getElementById('m-toast')
    if (!el || !msg) return
    el.textContent = String(msg)
    el.classList.add('show')
    clearTimeout(showToast._t)
    showToast._t = setTimeout(() => el.classList.remove('show'), ms)
  }

  function normalizeGatewayEntry(g) {
    if (!g || typeof g !== 'object') return null
    const baseUrl = String(g.baseUrl || '').replace(/\/+$/, '')
    const lanUrl = String(g.lanUrl || '').replace(/\/+$/, '')
    const vipUrl = String(g.vipUrl || '').replace(/\/+$/, '')
    const token = String(g.token || '').trim()
    const certSha256 = String(g.certSha256 || '').replace(/:/g, '').trim().toLowerCase()
    const hostName = String(g.hostName || '').trim()
    if (!token && !baseUrl && !lanUrl && !vipUrl) return null
    const id = String(g.id || certSha256 || hostName || baseUrl || lanUrl || vipUrl || `gw_${Date.now()}`).trim()
    return {
      id,
      baseUrl,
      lanUrl,
      vipUrl,
      token,
      certSha256,
      hostName,
      updatedAt: Number(g.updatedAt) || Date.now(),
    }
  }

  function upsertGateway(entry, makeActive = true) {
    const norm = normalizeGatewayEntry(entry)
    if (!norm) return null
    const list = Array.isArray(nativeConfig.gateways) ? nativeConfig.gateways.map(normalizeGatewayEntry).filter(Boolean) : []
    const idx = list.findIndex((g) =>
      (norm.certSha256 && g.certSha256 && g.certSha256 === norm.certSha256) ||
      (norm.id && g.id === norm.id) ||
      (norm.hostName && g.hostName && g.hostName === norm.hostName)
    )
    if (idx >= 0) {
      list[idx] = { ...list[idx], ...norm, updatedAt: Date.now() }
    } else {
      list.unshift(norm)
    }
    nativeConfig.gateways = list.slice(0, 10)
    if (makeActive) {
      nativeConfig.activeGatewayId = norm.id
      nativeConfig.baseUrl = norm.baseUrl
      nativeConfig.lanUrl = norm.lanUrl
      nativeConfig.vipUrl = norm.vipUrl
      nativeConfig.token = norm.token
      nativeConfig.certSha256 = norm.certSha256
      nativeConfig.hostName = norm.hostName
      mobileToken = norm.token
      activeBaseUrl = norm.lanUrl || norm.vipUrl || norm.baseUrl || ''
    }
    return norm
  }

  function persistConfig() {
    const list = Array.isArray(nativeConfig.gateways)
      ? nativeConfig.gateways.map(normalizeGatewayEntry).filter(Boolean)
      : []
    if (!list.length && (nativeConfig.baseUrl || nativeConfig.lanUrl || mobileToken)) {
      const single = normalizeGatewayEntry({
        baseUrl: nativeConfig.baseUrl,
        lanUrl: nativeConfig.lanUrl,
        token: mobileToken || nativeConfig.token,
        certSha256: nativeConfig.certSha256,
        hostName: nativeConfig.hostName,
      })
      if (single) list.push(single)
    }
    const payload = {
      baseUrl: nativeConfig.baseUrl || '',
      lanUrl: nativeConfig.lanUrl || '',
      vipUrl: nativeConfig.vipUrl || '',
      token: mobileToken || nativeConfig.token || '',
      certSha256: nativeConfig.certSha256 || '',
      hostName: nativeConfig.hostName || '',
      gateways: list,
      activeGatewayId: nativeConfig.activeGatewayId || list[0]?.id || '',
      easytierConfig: nativeConfig.easytierConfig || null,
    }
    nativeConfig = payload
    try { localStorage.setItem(STORAGE_TOKEN_KEY, payload.token) } catch {}
    try { localStorage.setItem(STORAGE_CONFIG_KEY, JSON.stringify(payload)) } catch {}
    try {
      if (window.QLinkBridge && typeof window.QLinkBridge.saveConfigJson === 'function') {
        window.QLinkBridge.saveConfigJson(JSON.stringify(payload))
      }
    } catch {}
  }

  function parsePairingInput(raw) {
    const text = String(raw || '').trim()
    if (!text) return null

    // 1. qlink://pair?h=...&lan=...&vip=...&p=...&t=...&fp=...&n=...&rn=...&rs=...
    if (/^qlink:\/\/pair/i.test(text)) {
      try {
        const u = new URL(text.replace(/^qlink:\/\//i, 'https://'))
        const h = (u.searchParams.get('h') || '').trim()
        const lan = (u.searchParams.get('lan') || '').trim()
        const vip = (u.searchParams.get('vip') || '').trim()
        const p = (u.searchParams.get('p') || '47996').trim()
        const t = (u.searchParams.get('t') || '').trim()
        const fp = (u.searchParams.get('fp') || '').replace(/:/g, '').trim().toLowerCase()
        const n = (u.searchParams.get('n') || '').trim()
        const rn = (u.searchParams.get('rn') || '').trim()
        const rs = (u.searchParams.get('rs') || '').trim()
        if (!t) return null
        if (rn && rs) {
          nativeConfig.easytierConfig = {
            ...(nativeConfig.easytierConfig || {}),
            roomName: rn,
            roomSecret: rs,
          }
        }
        const baseUrl = h ? `https://${h}:${p}` : (lan ? `https://${lan}:${p}` : (vip ? `https://${vip}:${p}` : ''))
        const lanUrl = lan ? `https://${lan}:${p}` : ''
        const vipUrl = vip ? `https://${vip}:${p}` : ''
        return { baseUrl, lanUrl, vipUrl, token: t, certSha256: fp, hostName: n }
      } catch {
        return null
      }
    }

    // 2. https://host:port/?token=...
    if (/^https?:\/\//i.test(text)) {
      try {
        const u = new URL(text)
        const t = (u.searchParams.get('token') || '').trim()
        const baseUrl = `${u.protocol}//${u.host}`
        if (!t) return null
        return { baseUrl, lanUrl: '', token: t, certSha256: nativeConfig.certSha256 || '', hostName: u.hostname }
      } catch {
        return null
      }
    }

    // 3. Raw token string
    return {
      baseUrl: nativeConfig.baseUrl || '',
      lanUrl: nativeConfig.lanUrl || '',
      token: text,
      certSha256: nativeConfig.certSha256 || '',
      hostName: nativeConfig.hostName || '',
    }
  }

  function getApiBase() {
    if (isNativeApp()) {
      return (activeBaseUrl || nativeConfig.baseUrl || nativeConfig.lanUrl || '').replace(/\/+$/, '')
    }
    if (window.QLinkBridge && typeof window.QLinkBridge.getGatewayBase === 'function') {
      const base = window.QLinkBridge.getGatewayBase()
      if (base) return base.replace(/\/+$/, '')
    }
    return ''
  }

  function hydrateConfigObject(parsed) {
    if (!parsed || typeof parsed !== 'object') return
    const rawList = Array.isArray(parsed.gateways) ? parsed.gateways.map(normalizeGatewayEntry).filter(Boolean) : []
    const topSingle = normalizeGatewayEntry({
      baseUrl: parsed.baseUrl,
      lanUrl: parsed.lanUrl,
      token: parsed.token,
      certSha256: parsed.certSha256,
      hostName: parsed.hostName,
    })
    if (topSingle && !rawList.some((g) => (topSingle.certSha256 && g.certSha256 === topSingle.certSha256) || g.id === topSingle.id)) {
      rawList.unshift(topSingle)
    }
    const active = rawList.find((g) => g.id === parsed.activeGatewayId) || rawList[0] || topSingle
    nativeConfig = {
      baseUrl: active?.baseUrl || String(parsed.baseUrl || '').replace(/\/+$/, ''),
      lanUrl: active?.lanUrl || String(parsed.lanUrl || '').replace(/\/+$/, ''),
      vipUrl: active?.vipUrl || String(parsed.vipUrl || '').replace(/\/+$/, ''),
      token: active?.token || String(parsed.token || '').trim(),
      certSha256: active?.certSha256 || String(parsed.certSha256 || '').replace(/:/g, '').trim().toLowerCase(),
      hostName: active?.hostName || String(parsed.hostName || '').trim(),
      gateways: rawList,
      activeGatewayId: active?.id || '',
      easytierConfig: parsed.easytierConfig || nativeConfig.easytierConfig || null,
    }
    if (nativeConfig.token) mobileToken = nativeConfig.token
    activeBaseUrl = nativeConfig.lanUrl || nativeConfig.vipUrl || nativeConfig.baseUrl || ''
  }

  function initConfigAndToken() {
    // 0. Restore auto-clipboard preference (default ON)
    try {
      const savedAuto = localStorage.getItem(STORAGE_AUTOCLIP_KEY)
      autoClipEnabled = savedAuto === null ? true : savedAuto === '1'
    } catch {}

    // 1. Native Android SharedPreferences config
    if (window.QLinkBridge && typeof window.QLinkBridge.loadConfigJson === 'function') {
      try {
        const raw = window.QLinkBridge.loadConfigJson()
        hydrateConfigObject(JSON.parse(raw || '{}'))
      } catch {}
    }

    // 2. Fallback to localStorage config
    if (!mobileToken || (isNativeApp() && !nativeConfig.baseUrl && !nativeConfig.lanUrl)) {
      try {
        const savedCfg = JSON.parse(localStorage.getItem(STORAGE_CONFIG_KEY) || '{}')
        hydrateConfigObject(savedCfg)
      } catch {}
    }

    // 3. Browser URL ?token= parameter
    const params = new URLSearchParams(window.location.search)
    const urlToken = params.get('token')
    if (urlToken) {
      mobileToken = urlToken.trim()
      try { localStorage.setItem(STORAGE_TOKEN_KEY, mobileToken) } catch {}
      try {
        params.delete('token')
        const cleanUrl = window.location.pathname + (params.toString() ? `?${params.toString()}` : '')
        window.history.replaceState({}, '', cleanUrl)
      } catch {}
      return
    }

    if (!mobileToken && window.QLinkBridge && typeof window.QLinkBridge.getToken === 'function') {
      const bridgeToken = window.QLinkBridge.getToken()
      if (bridgeToken) {
        mobileToken = String(bridgeToken).trim()
        return
      }
    }

    if (!mobileToken) {
      try {
        mobileToken = localStorage.getItem(STORAGE_TOKEN_KEY) || ''
      } catch {}
    }
  }

  async function nativeRequestWithFailover(path, method, headers, bodyStr) {
    // Build ordered list of { gw, url } candidates across active gateway AND all other paired gateways
    const gateways = Array.isArray(nativeConfig.gateways) && nativeConfig.gateways.length
      ? [...nativeConfig.gateways]
      : (nativeConfig.baseUrl || nativeConfig.lanUrl
          ? [{
              id: nativeConfig.activeGatewayId || 'default',
              baseUrl: nativeConfig.baseUrl,
              lanUrl: nativeConfig.lanUrl,
              token: mobileToken || nativeConfig.token,
              certSha256: nativeConfig.certSha256,
              hostName: nativeConfig.hostName,
            }]
          : [])

    // Put active gateway first
    gateways.sort((a, b) => (a.id === nativeConfig.activeGatewayId ? -1 : (b.id === nativeConfig.activeGatewayId ? 1 : 0)))

    const attempts = []
    const seen = new Set()
    const pushAttempt = (gw, base) => {
      const clean = String(base || '').replace(/\/+$/, '')
      if (!clean) return
      const key = `${gw.id}|${clean}`
      if (seen.has(key)) return
      seen.add(key)
      attempts.push({ gw, base: clean })
    }

    for (const gw of gateways) {
      if (gw.id === nativeConfig.activeGatewayId && activeBaseUrl) pushAttempt(gw, activeBaseUrl)
      pushAttempt(gw, gw.lanUrl)
      pushAttempt(gw, gw.vipUrl)
      pushAttempt(gw, gw.baseUrl)
    }

    if (!attempts.length) {
      throw new Error('未绑定电脑，请先扫码绑定')
    }

    const executeAttempt = async ({ gw, base }) => {
      const url = `${base}${path}`
      const reqHeaders = { ...headers, 'x-qlink-mobile-token': gw.token || mobileToken }
      const res = await callNative('apiRequest', [
        method,
        url,
        JSON.stringify(reqHeaders),
        bodyStr,
        gw.certSha256 || '',
      ], 15000)
      if (res && Number(res.status) > 0) {
        return { gw, base, res }
      }
      throw new Error(res?.error || '电脑暂不可达')
    }

    const commitHit = ({ gw, base, res }) => {
      activeBaseUrl = base
      if (gw.id && gw.id !== nativeConfig.activeGatewayId) {
        // 自动故障转移到另一台在线的已配对电脑
        nativeConfig.activeGatewayId = gw.id
        nativeConfig.baseUrl = gw.baseUrl
        nativeConfig.lanUrl = gw.lanUrl
        nativeConfig.token = gw.token
        nativeConfig.certSha256 = gw.certSha256
        nativeConfig.hostName = gw.hostName
        mobileToken = gw.token || mobileToken
        persistConfig()
      }
      let parsed = { ok: Boolean(res.ok), error: res.error || `HTTP ${res.status}` }
      if (res.body) {
        try { parsed = JSON.parse(res.body) } catch {}
      }
      return { status: Number(res.status), data: parsed }
    }

    const raceFirstOk = (batch) => new Promise((resolve, reject) => {
      if (!batch.length) return reject(new Error('电脑暂不可达'))
      let remaining = batch.length
      let settled = false
      let lastErr = null
      for (const item of batch) {
        executeAttempt(item).then(
          (hit) => {
            if (!settled) {
              settled = true
              resolve(hit)
            }
          },
          (err) => {
            lastErr = err
            remaining -= 1
            if (remaining === 0 && !settled) {
              reject(lastErr || new Error('电脑暂不可达'))
            }
          }
        )
      }
    })

    // GET 请求优先并行竞速当前主机的局域网/公网地址，失败再并行故障转移到其他已配对电脑（避免 5G 下串行干等超时）
    if (method === 'GET' || method === 'HEAD') {
      const activeBatch = attempts.filter((a) => a.gw.id === nativeConfig.activeGatewayId)
      const fallbackBatch = attempts.filter((a) => a.gw.id !== nativeConfig.activeGatewayId)
      if (activeBatch.length) {
        try {
          return commitHit(await raceFirstOk(activeBatch))
        } catch (err) {
          if (!fallbackBatch.length) throw err
        }
      }
      return commitHit(await raceFirstOk(fallbackBatch.length ? fallbackBatch : attempts))
    }

    let lastErr = null
    for (const item of attempts) {
      try {
        return commitHit(await executeAttempt(item))
      } catch (err) {
        lastErr = err
      }
    }
    throw lastErr || new Error('电脑暂不可达')
  }

  async function apiFetch(path, opts = {}) {
    const method = (opts.method || 'GET').toUpperCase()
    const headers = {
      ...(opts.headers || {}),
      'x-qlink-mobile-token': mobileToken,
    }
    if (opts.json !== undefined) {
      headers['Content-Type'] = 'application/json'
    }
    const bodyStr = opts.json !== undefined ? JSON.stringify(opts.json) : (opts.body || '')

    if (isNativeApp()) {
      return nativeRequestWithFailover(path, method, headers, typeof bodyStr === 'string' ? bodyStr : '')
    }

    const res = await fetch(`${getApiBase()}${path}`, {
      method,
      headers,
      body: method === 'GET' || method === 'HEAD' ? undefined : bodyStr,
    })
    const data = await res.json().catch(() => ({ ok: false, error: `HTTP ${res.status}` }))
    return { status: res.status, data }
  }

  function switchTab(name) {
    document.querySelectorAll('.m-tab-btn').forEach((b) => {
      b.classList.toggle('active', b.dataset.mtab === name)
    })
    document.querySelectorAll('.m-tab').forEach((s) => {
      s.classList.toggle('active', s.id === `mtab-${name}`)
    })
    if (name === 'files') {
      refreshPcFileList()
    }
  }

  document.querySelectorAll('.m-tab-btn').forEach((b) => {
    b.addEventListener('click', () => switchTab(b.dataset.mtab))
  })

  function hydrateDeviceSelectors() {
    const selects = [document.getElementById('m-file-device'), document.getElementById('m-clip-device')]
    for (const sel of selects) {
      if (!sel) continue
      const prev = sel.value
      sel.innerHTML = allDevices.map((d) => {
        const tag = d.online ? '在线' : '离线'
        const localTag = d.isLocal ? ' · 网关主机' : ''
        return `<option value="${escapeHtml(d.id)}">${escapeHtml(d.name)} (${tag}${localTag})</option>`
      }).join('')
      if (prev && allDevices.some((d) => d.id === prev)) sel.value = prev
    }
  }

  function renderDevices(offlineMode = false) {
    const listEl = document.getElementById('m-device-list')
    if (!allDevices.length) {
      listEl.innerHTML = `<div class="m-empty">暂无设备，请先在 PC 端加入房间或点击右上角扫码绑定。</div>`
      return
    }
    listEl.innerHTML = allDevices.map((dev) => {
      const pc = dev.powerControl || {}
      const hasBemfa = Boolean(pc.bemfa?.enabled)
      const hasWol = Boolean(pc.wol?.enabled && pc.wol?.mac)
      const hasWebhook = Boolean(pc.webhook?.enabled && pc.webhook?.bootUrl)
      const hasAnyPower = hasBemfa || hasWol || hasWebhook

      const hostBadge = dev.online
        ? `<span class="m-pill ok">🟢 电脑运行中</span>`
        : `<span class="m-pill">⚫ 电脑已关机</span>`

      let cardBadge = `<span class="m-pill">未配开机通道</span>`
      if (hasBemfa) {
        if (dev.cardStatus?.online === true) {
          cardBadge = `<span class="m-pill card-ok">⚡ 开机卡待机在线</span>`
        } else if (dev.cardStatus?.online === false) {
          cardBadge = `<span class="m-pill warn">⚠️ 开机卡离线</span>`
        } else {
          cardBadge = `<span class="m-pill card-ok">⚡ 巴法云开机卡</span>`
        }
      } else if (hasWol) {
        cardBadge = `<span class="m-pill card-ok">🌐 WoL 就绪</span>`
      } else if (hasWebhook) {
        cardBadge = `<span class="m-pill card-ok">🔗 Webhook 就绪</span>`
      }

      const diagHtml = dev.cardStatus?.diagnostic?.message
        ? `<div class="m-dev-diag">💡 ${escapeHtml(dev.cardStatus.diagnostic.message)}</div>`
        : ''

      const subAddr = [dev.lanIps?.[0], dev.virtualIp, dev.publicHost].filter(Boolean).join(' · ') || '离线缓存设备'

      const actionButtons = dev.online
        ? `
          <button class="m-btn m-btn-primary" style="flex:1;" data-m-stream="${escapeHtml(dev.id)}">▶ 立即串流</button>
          <button class="m-btn m-btn-secondary" data-m-power-sheet="${escapeHtml(dev.id)}">⚡ 电源</button>
        `
        : `
          <button class="m-btn m-btn-wake" style="flex:1;" data-m-boot="${escapeHtml(dev.id)}" ${hasAnyPower ? '' : 'disabled'}>⚡ 远程开机</button>
          <button class="m-btn m-btn-secondary" data-m-power-sheet="${escapeHtml(dev.id)}" ${hasAnyPower ? '' : 'disabled'}>更多电源</button>
        `

      return `
        <div class="m-dev-card ${dev.online ? 'online' : ''}">
          <div class="m-dev-top">
            <div>
              <div class="m-dev-name">${escapeHtml(dev.name)}${dev.isLocal ? ' <span style="font-size:11px;color:#60a5fa;font-weight:500;">(网关主机)</span>' : ''}</div>
              <div class="m-dev-ip">${escapeHtml(subAddr)}</div>
            </div>
            ${offlineMode ? `<span class="m-pill warn">离线模式</span>` : ''}
          </div>
          <div class="m-dual-status">
            ${hostBadge}
            ${cardBadge}
          </div>
          ${diagHtml}
          <div class="m-dev-actions">
            ${actionButtons}
          </div>
        </div>
      `
    }).join('')
  }

  function renderBootTracker() {
    const wrap = document.getElementById('m-boot-tracker')
    if (!bootTrackState) {
      wrap.style.display = 'none'
      return
    }
    wrap.style.display = 'block'
    const elapsed = Math.floor((Date.now() - bootTrackState.startedAt) / 1000)
    document.getElementById('m-boot-title').textContent = bootTrackState.online
      ? `🎉 ${bootTrackState.deviceName} 已上线！`
      : `⚡ 正在唤醒 ${bootTrackState.deviceName}`

    const stepsHtml = [
      `<div class="m-boot-step done">① ${escapeHtml(bootTrackState.ackText || '远程开机指令已签收')}</div>`,
      `<div class="m-boot-step ${bootTrackState.online ? 'done' : 'active'}">② ${bootTrackState.online ? `主机启动完成进房（用时 ${bootTrackState.doneSec}s）` : `正在等待主机启动进房（已耗时 ${elapsed}s）...`}</div>`,
      `<div class="m-boot-step ${bootTrackState.online ? 'done' : ''}">③ ${bootTrackState.online ? '串流通道已就绪，点击下方按钮进入桌面' : '等待主机进入房间后自动高亮串流按钮'}</div>`,
    ].join('')
    document.getElementById('m-boot-steps').innerHTML = stepsHtml

    const diagEl = document.getElementById('m-boot-diag')
    if (!bootTrackState.online && elapsed >= 50) {
      diagEl.style.display = 'block'
      diagEl.textContent = '⚠️ 指令已送达超过 50 秒但主机未启动：请检查主板 POWER SW 杜邦线是否松动；光耦款开机卡区分正负极，把杜邦头反插 180° 即可解决。'
    } else {
      diagEl.style.display = 'none'
    }

    const ctaEl = document.getElementById('m-boot-cta')
    if (bootTrackState.online) {
      ctaEl.style.display = 'block'
      ctaEl.innerHTML = `<button class="m-btn m-btn-primary m-full" data-m-stream="${escapeHtml(bootTrackState.deviceId)}">▶ 立即串流到桌面</button>`
    } else {
      ctaEl.style.display = 'none'
    }
  }

  function startBootTracking(dev, ackText) {
    clearInterval(bootTrackerTimer)
    bootTrackState = {
      deviceId: dev.id,
      deviceName: dev.name,
      ackText,
      startedAt: Date.now(),
      online: false,
      doneSec: 0,
    }
    renderBootTracker()
    bootTrackerTimer = setInterval(async () => {
      if (!bootTrackState) return clearInterval(bootTrackerTimer)
      renderBootTracker()
      const elapsed = Math.floor((Date.now() - bootTrackState.startedAt) / 1000)
      if (elapsed % 3 === 0 && !bootTrackState.online) {
        await refreshSnapshot(true)
        if (!bootTrackState) return clearInterval(bootTrackerTimer)
        const updated = allDevices.find((d) => d.id === bootTrackState.deviceId)
        if (updated && updated.online) {
          bootTrackState.online = true
          bootTrackState.doneSec = elapsed
          renderBootTracker()
          clearInterval(bootTrackerTimer)
        }
      }
      if (elapsed > 180) clearInterval(bootTrackerTimer)
    }, 1000)
  }

  document.getElementById('btn-m-boot-close').addEventListener('click', () => {
    clearInterval(bootTrackerTimer)
    bootTrackState = null
    renderBootTracker()
  })

  function getMeshStatusSafe() {
    try {
      if (window.QLinkBridge && typeof window.QLinkBridge.getMeshStatus === 'function') {
        return JSON.parse(window.QLinkBridge.getMeshStatus() || '{}')
      }
    } catch {}
    return { available: false, running: false, connecting: false, virtualIp: '', roomName: '', error: '' }
  }

  function refreshMeshStatusUi() {
    const bar = document.getElementById('m-mesh-bar')
    if (!bar) return
    if (!isNativeApp() || !window.QLinkBridge || typeof window.QLinkBridge.getMeshStatus !== 'function') {
      bar.style.display = 'none'
      return
    }
    const st = getMeshStatusSafe()
    bar.style.display = 'flex'
    const titleEl = document.getElementById('m-mesh-title')
    const subEl = document.getElementById('m-mesh-sub')
    const btnEl = document.getElementById('btn-m-mesh-toggle')
    if (st.running) {
      bar.classList.add('online')
      if (titleEl) titleEl.textContent = `跨网直连已开启 · ${st.virtualIp || '10.144.x.x'}`
      if (subEl) subEl.textContent = `房间 ${st.roomName || 'qlink-room'} · 4G/5G/异地免路由器直连全部电脑`
      if (btnEl) {
        btnEl.textContent = '断开'
        btnEl.className = 'm-btn m-btn-secondary m-btn-xs'
        btnEl.disabled = false
      }
    } else if (st.connecting) {
      bar.classList.remove('online')
      if (titleEl) titleEl.textContent = '正在建立跨网直连通道...'
      if (subEl) subEl.textContent = '正在接入加密虚拟内网，请稍候'
      if (btnEl) {
        btnEl.textContent = '连接中...'
        btnEl.disabled = true
      }
    } else {
      bar.classList.remove('online')
      if (titleEl) titleEl.textContent = '跨网直连引擎（免路由器设置）'
      if (subEl) {
        subEl.textContent = st.error
          ? `上次提示：${st.error}`
          : '开启后可在 4G/5G 或任意 Wi-Fi 下直连家里与公司全部电脑'
      }
      if (btnEl) {
        btnEl.textContent = '一键开启'
        btnEl.className = 'm-btn m-btn-primary m-btn-xs'
        btnEl.disabled = false
      }
    }
  }

  async function ensureMeshVpnRunning(silent = false) {
    if (!isNativeApp() || !window.QLinkBridge || typeof window.QLinkBridge.startMeshVpn !== 'function') {
      return { ok: false, running: false }
    }
    const cur = getMeshStatusSafe()
    if (cur.running) return { ok: true, running: true, ...cur }
    const etCfg = nativeConfig.easytierConfig || lastSnapshot?.easytierConfig
    if (!etCfg || !etCfg.roomName) {
      if (!silent) showToast('请先连上任意一台电脑或重新扫码，以自动同步跨网房间密钥', 3600)
      return { ok: false, running: false }
    }
    try {
      if (!silent) showToast('正在一键开启跨网直连引擎...', 2200)
      const res = await callNative('startMeshVpn', [JSON.stringify(etCfg)], 15000)
      refreshMeshStatusUi()
      if (res && res.ok && res.running) {
        if (!silent) showToast(`跨网直连已就绪 (${res.virtualIp})`, 2200)
        return res
      }
      if (!silent && res && !res.canceled) {
        showToast(res.error || '跨网直连启动失败，将尝试局域网直连', 3200)
      }
      return res || { ok: false, running: false }
    } catch (err) {
      refreshMeshStatusUi()
      return { ok: false, running: false, error: err.message }
    }
  }

  async function launchStreamForDevice(deviceId) {
    const dev = allDevices.find((d) => d.id === deviceId)
    if (!dev) return

    let mesh = getMeshStatusSafe()
    // 优先保证跨网直连：如果目标设备有 10.144.x.x 虚拟内网 IP 且当前是异地/非本地网关，自动一键开启内置 EasyTier VPN
    if (dev.virtualIp && !mesh.running && mesh.available && (nativeConfig.easytierConfig || lastSnapshot?.easytierConfig)) {
      const res = await ensureMeshVpnRunning(false)
      if (res && res.running) {
        mesh = res
        // 等待 EasyTier 完成公网中继/P2P 首次握手，避免 Artemis 立刻探测超时
        await new Promise((r) => setTimeout(r, 1500))
      }
    }

    // 选路策略：跨网引擎已运行时优先走 10.144.x.x 虚拟内网 IP（跨网/异地/5G/公司全通），否则回退公网/局域网 IP
    let targetHost = ''
    if (mesh.running && dev.virtualIp) {
      targetHost = dev.virtualIp
    } else if (dev.isLocal) {
      targetHost = dev.lanIps?.[0] || dev.publicHost || dev.virtualIp || ''
    } else {
      targetHost = dev.publicHost || dev.virtualIp || dev.lanIps?.[0] || ''
    }

    const payload = JSON.stringify({
      deviceId: dev.id,
      name: dev.name,
      host: targetHost,
      lanIps: dev.lanIps || [],
      virtualIp: dev.virtualIp || '',
      publicHost: dev.publicHost || '',
    })
    if (window.QLinkBridge && typeof window.QLinkBridge.launchStream === 'function') {
      window.QLinkBridge.launchStream(payload)
      showToast(`正在直连 ${dev.name} (${targetHost})...`)
      return
    }
    if (window.QLinkBridge && typeof window.QLinkBridge.openNativeStream === 'function') {
      window.QLinkBridge.openNativeStream(targetHost || dev.name)
      showToast(`正在直连 ${dev.name} (${targetHost})...`)
      return
    }
    showToast(`请在 Android QLink 一体化 App 中一键串流，或使用 Artemis 连接 ${targetHost || dev.name}`, 4500)
  }

  async function runNativeOfflineWake(dev, prefixMsg) {
    try {
      const res = await callNative('sendOfflineWake', [JSON.stringify(dev)], 20000)
      if (res && res.ok) {
        const msg = res.message || prefixMsg || '已通过手机端离线通道发送唤醒指令'
        startBootTracking(dev, msg)
        showToast(msg)
      } else {
        showToast(res?.error || '手机端离线唤醒失败', 4500)
      }
    } catch (err) {
      showToast(err?.message || '手机端离线唤醒失败', 4500)
    }
  }

  async function triggerRemoteBoot(deviceId) {
    const dev = allDevices.find((d) => d.id === deviceId)
    if (!dev) return
    if (dev.online) {
      showToast('电脑当前在线运行中，已自动拦截开机指令以防误关机')
      return
    }
    // If offline (no gateway reachable) and native Android bridge exists, use native offline wake!
    if (!lastSnapshot && isNativeApp()) {
      await runNativeOfflineWake(dev, '已通过手机端离线通道发送唤醒指令')
      return
    }
    try {
      const { data } = await apiFetch('/api/power-action', {
        method: 'POST',
        json: { deviceId: dev.id, action: 'boot', isHostOnline: false },
      })
      if (data.ok) {
        startBootTracking(dev, data.message || '远程开机指令已签收')
        showToast(data.message || '开机指令已发送')
      } else {
        showToast(data.error || '发送开机指令失败', 4500)
      }
    } catch {
      if (isNativeApp()) {
        await runNativeOfflineWake(dev, '网关暂不可达，已自动改走手机端离线唤醒通道')
      } else {
        showToast('网关暂不可达，请检查网络或使用 Android App 离线唤醒', 4500)
      }
    }
  }

  function bindHoldToConfirm(btn, durationMs, onConfirmed) {
    let startTs = 0
    let rafId = null
    const fill = btn.querySelector('.m-hold-fill')
    const reset = () => {
      startTs = 0
      if (rafId) cancelAnimationFrame(rafId)
      rafId = null
      if (fill) fill.style.width = '0%'
    }
    const tick = () => {
      if (!startTs) return
      const pct = Math.min(100, ((Date.now() - startTs) / durationMs) * 100)
      if (fill) fill.style.width = `${pct}%`
      if (pct >= 100) {
        reset()
        onConfirmed()
      } else {
        rafId = requestAnimationFrame(tick)
      }
    }
    const start = (e) => {
      e.preventDefault()
      if (startTs) return
      startTs = Date.now()
      rafId = requestAnimationFrame(tick)
    }
    btn.addEventListener('pointerdown', start)
    btn.addEventListener('pointerup', reset)
    btn.addEventListener('pointerleave', reset)
    btn.addEventListener('pointercancel', reset)
  }

  function openPowerSheet(deviceId) {
    const dev = allDevices.find((d) => d.id === deviceId)
    if (!dev) return
    const sheet = document.getElementById('m-power-sheet')
    document.getElementById('m-sheet-title').textContent = `⚡ ${dev.name} · 电源管理`
    const body = document.getElementById('m-sheet-body')

    if (dev.online) {
      body.innerHTML = `
        <div class="m-hint">电脑当前在线运行中：已禁用硬件短按开机以防误关机。建议使用下方 OS 安全电源指令。</div>
        <div class="m-sheet-group">
          <button class="m-btn m-btn-secondary m-full" id="m-act-reboot">🔄 系统安全重启（5 秒延迟）</button>
          <button class="m-btn m-btn-secondary m-full" id="m-act-shutdown">⏻ 系统安全关机（5 秒延迟）</button>
          <button class="m-btn m-btn-secondary m-full" id="m-act-cancel-sd">↩ 取消计划中的关机/重启</button>
        </div>
        <details class="m-danger-fold">
          <summary>⚠️ 系统卡死应急强断电（展开高危操作）</summary>
          <p class="m-hint" style="margin-top:8px;">仅在系统彻底死机蓝屏无法响应时使用，长按下方按钮 2 秒触发硬件强制断电。</p>
          <button class="m-btn m-btn-danger m-full m-hold-btn" id="m-act-force-off">
            <span class="m-hold-fill"></span>
            <span class="m-hold-text">按住 2 秒确认：强制断电</span>
          </button>
        </details>
      `
      body.querySelector('#m-act-reboot').addEventListener('click', () => runSheetPowerAction(dev, 'reboot', false))
      body.querySelector('#m-act-shutdown').addEventListener('click', () => runSheetPowerAction(dev, 'shutdown', false))
      body.querySelector('#m-act-cancel-sd').addEventListener('click', () => runSheetPowerAction(dev, 'cancel-shutdown', false))
      bindHoldToConfirm(body.querySelector('#m-act-force-off'), 2000, () => runSheetPowerAction(dev, 'force-off', true))
    } else {
      body.innerHTML = `
        <div class="m-hint">电脑当前已离线。如遇到死机假关机状态，可使用下方「死机一键强重启」（强断电 → 等 8 秒放完电容 → 自动补发短按开机）。</div>
        <div class="m-sheet-group">
          <button class="m-btn m-btn-wake m-full" id="m-act-boot">⚡ 正常远程开机</button>
        </div>
        <details class="m-danger-fold" open>
          <summary>🔄 死机一键强重启（两段式安全救活）</summary>
          <p class="m-hint" style="margin-top:8px;">长按 2 秒触发：先下发硬件强断电 → 倒计时等 8 秒释放电容 → 自动补发短按开机。</p>
          <button class="m-btn m-btn-danger m-full m-hold-btn" id="m-act-force-reboot">
            <span class="m-hold-fill"></span>
            <span class="m-hold-text">按住 2 秒确认：死机一键强重启</span>
          </button>
        </details>
      `
      body.querySelector('#m-act-boot').addEventListener('click', () => {
        closePowerSheet()
        triggerRemoteBoot(dev.id)
      })
      bindHoldToConfirm(body.querySelector('#m-act-force-reboot'), 2000, () => runSheetPowerAction(dev, 'force-reboot', true))
    }
    sheet.style.display = 'flex'
  }

  function closePowerSheet() {
    document.getElementById('m-power-sheet').style.display = 'none'
  }

  document.getElementById('btn-m-sheet-close').addEventListener('click', closePowerSheet)
  document.getElementById('m-power-sheet').addEventListener('click', (e) => {
    if (e.target.id === 'm-power-sheet') closePowerSheet()
  })

  async function runSheetPowerAction(dev, action, allowForce) {
    closePowerSheet()
    if (action === 'force-reboot') {
      showToast('正在执行两段式强重启（强断电 → 等待 8 秒 → 自动开机）...', 6000)
    }
    try {
      const { data } = await apiFetch('/api/power-action', {
        method: 'POST',
        json: { deviceId: dev.id, action, isHostOnline: Boolean(dev.online), allowForce },
      })
      if (data.ok) {
        showToast(data.message || '电源指令已执行', 4500)
        if (action === 'force-reboot') {
          startBootTracking(dev, '已完成强断电并自动补发开机指令')
        }
      } else {
        showToast(data.error || '执行失败', 4500)
      }
    } catch {
      showToast('网络中断或网关离线，指令未能送达', 4500)
    }
  }

  // Event delegation for device cards, boot tracker CTA, and native downloads
  document.addEventListener('click', async (e) => {
    const streamBtn = e.target.closest('[data-m-stream]')
    if (streamBtn) return launchStreamForDevice(streamBtn.dataset.mStream)
    const bootBtn = e.target.closest('[data-m-boot]')
    if (bootBtn) return triggerRemoteBoot(bootBtn.dataset.mBoot)
    const sheetBtn = e.target.closest('[data-m-power-sheet]')
    if (sheetBtn) return openPowerSheet(sheetBtn.dataset.mPowerSheet)

    const dlBtn = e.target.closest('[data-m-native-dl]')
    if (dlBtn && isNativeApp() && typeof window.QLinkBridge.downloadFile === 'function') {
      e.preventDefault()
      const url = dlBtn.dataset.mNativeDl
      const fileName = dlBtn.dataset.mFileName || 'qlink-file.bin'
      showToast(`正在下载 ${fileName}...`, 2500)
      try {
        const res = await callNative('downloadFile', [url, fileName, mobileToken, nativeConfig.certSha256 || ''], 300000)
        if (res && res.ok) {
          showToast(`已下载到手机：${res.savedPath || fileName}`, 4500)
        } else {
          showToast(res?.error || '下载失败', 4500)
        }
      } catch (err) {
        showToast(err?.message || '下载失败', 4500)
      }
    }
  })

  // --- Files: Upload & PC-to-Phone Download ---
  document.getElementById('btn-m-pick-upload').addEventListener('click', async () => {
    if (isNativeApp() && typeof window.QLinkBridge.pickAndUploadFiles === 'function') {
      const base = getApiBase()
      if (!base || !mobileToken) {
        return showToast('请先扫码绑定电脑网关')
      }
      const deviceId = document.getElementById('m-file-device').value || 'local'
      const wrap = document.getElementById('m-upload-progress-wrap')
      try {
        const res = await callNative('pickAndUploadFiles', [base, mobileToken, nativeConfig.certSha256 || '', deviceId], 600000)
        wrap.style.display = 'none'
        if (res?.canceled) return
        if (res && res.ok) {
          showToast(res.okCount === res.total
            ? `已成功发送 ${res.okCount} 个文件到电脑`
            : `成功 ${res.okCount}/${res.total} 个文件`)
          refreshPcFileList()
        } else {
          showToast(res?.error || '文件上传失败', 4500)
        }
      } catch (err) {
        wrap.style.display = 'none'
        showToast(err?.message || '文件上传失败', 4500)
      }
      return
    }
    document.getElementById('m-file-input').click()
  })

  document.getElementById('m-file-input').addEventListener('change', async (e) => {
    const files = Array.from(e.target.files || [])
    e.target.value = ''
    if (!files.length) return
    const deviceId = document.getElementById('m-file-device').value || 'local'
    const wrap = document.getElementById('m-upload-progress-wrap')
    const txt = document.getElementById('m-upload-progress-text')
    const fill = document.getElementById('m-upload-progress-fill')
    wrap.style.display = 'block'

    let okCount = 0
    for (let i = 0; i < files.length; i++) {
      const file = files[i]
      txt.textContent = `正在上传 (${i + 1}/${files.length})：${file.name}`
      fill.style.width = '0%'
      const ok = await new Promise((resolve) => {
        const xhr = new XMLHttpRequest()
        xhr.open('POST', `${getApiBase()}/api/upload?deviceId=${encodeURIComponent(deviceId)}&name=${encodeURIComponent(file.name)}`)
        xhr.setRequestHeader('x-qlink-mobile-token', mobileToken)
        xhr.setRequestHeader('x-file-name', encodeURIComponent(file.name))
        xhr.setRequestHeader('x-sender', encodeURIComponent('QLink 手机端'))
        xhr.upload.onprogress = (ev) => {
          if (ev.lengthComputable && ev.total > 0) {
            const pct = Math.round((ev.loaded / ev.total) * 100)
            fill.style.width = `${pct}%`
            txt.textContent = `正在上传 ${file.name} (${pct}%)`
          }
        }
        xhr.onload = () => resolve(xhr.status === 200)
        xhr.onerror = () => resolve(false)
        xhr.send(file)
      })
      if (ok) okCount++
    }
    wrap.style.display = 'none'
    showToast(okCount === files.length ? `已成功发送 ${okCount} 个文件到电脑` : `成功 ${okCount}/${files.length} 个文件`)
    refreshPcFileList()
  })

  async function refreshPcFileList() {
    const listEl = document.getElementById('m-pc-file-list')
    const deviceId = document.getElementById('m-file-device').value || 'local'
    if (!mobileToken) return
    listEl.innerHTML = `<div class="m-empty-sm">正在读取电脑文件列表...</div>`
    try {
      const { status, data } = await apiFetch(`/api/files/list?deviceId=${encodeURIComponent(deviceId)}`)
      if (status !== 200 || !data.ok) {
        listEl.innerHTML = `<div class="m-empty-sm">${escapeHtml(data.error || '无法读取该电脑的文件列表')}</div>`
        return
      }
      const files = data.files || []
      if (!files.length) {
        listEl.innerHTML = `<div class="m-empty-sm">电脑接收目录暂无文件（可将文件放入电脑 Downloads\\QLink-Received 后刷新）</div>`
        return
      }
      const nativeMode = isNativeApp()
      listEl.innerHTML = files.map((f) => {
        const dlUrl = `${getApiBase()}/api/files/download?deviceId=${encodeURIComponent(deviceId)}&name=${encodeURIComponent(f.name)}&token=${encodeURIComponent(mobileToken)}`
        const dlBtnHtml = nativeMode
          ? `<button class="m-chip-btn" data-m-native-dl="${escapeHtml(dlUrl)}" data-m-file-name="${escapeHtml(f.name)}" style="flex-shrink:0;">↓ 下载</button>`
          : `<a class="m-chip-btn" href="${dlUrl}" download="${escapeHtml(f.name)}" style="text-decoration:none; flex-shrink:0;">↓ 下载</a>`
        return `
          <div class="m-file-item">
            <div class="m-file-meta">
              <div class="m-file-name" title="${escapeHtml(f.name)}">${escapeHtml(f.name)}</div>
              <div class="m-file-sub">${formatBytes(f.size)} · ${escapeHtml(f.modifiedAt || '')}</div>
            </div>
            ${dlBtnHtml}
          </div>
        `
      }).join('')
    } catch {
      listEl.innerHTML = `<div class="m-empty-sm">网络离线，暂无法读取电脑文件</div>`
    }
  }

  document.getElementById('btn-m-files-refresh').addEventListener('click', refreshPcFileList)
  document.getElementById('m-file-device').addEventListener('change', refreshPcFileList)

  // --- Auto Bidirectional Clipboard Sync ---
  function updateClipPreview(text, dirLabel) {
    const prevEl = document.getElementById('m-clip-preview-text')
    const dirEl = document.getElementById('m-clip-last-dir')
    const taEl = document.getElementById('m-clip-text')
    if (prevEl && text) prevEl.textContent = text
    if (dirEl && dirLabel) dirEl.textContent = dirLabel
    if (taEl && text && document.activeElement !== taEl) taEl.value = text
  }

  async function pushPhoneClipboardToPc(text, silent = false) {
    const clean = String(text || '')
    if (!clean || clean === lastSyncedClipText) return false
    if (!lastSnapshot) return false
    const deviceId = document.getElementById('m-clip-device')?.value || 'local'
    try {
      const { status, data } = await apiFetch(`/api/clipboard?deviceId=${encodeURIComponent(deviceId)}`, {
        method: 'POST',
        json: { type: 'text', text: clean },
      })
      if (status === 200 && data.ok) {
        lastSyncedClipText = clean
        updateClipPreview(clean, '📱→🖥 已自动同步到电脑（直接 Ctrl+V）')
        if (!silent) showToast('手机剪贴板已自动同步到电脑，直接 Ctrl+V', 2200)
        return true
      }
    } catch {}
    return false
  }

  async function pullPcClipboardToPhone(silent = true) {
    if (autoClipBusy || !lastSnapshot) return false
    autoClipBusy = true
    try {
      const deviceId = document.getElementById('m-clip-device')?.value || 'local'
      const { status, data } = await apiFetch(`/api/clipboard?deviceId=${encodeURIComponent(deviceId)}`)
      if (status !== 200 || !data.ok) return false

      const imgWrap = document.getElementById('m-clip-img-wrap')
      if (data.type === 'image' && data.base64) {
        document.getElementById('m-clip-img').src = `data:image/png;base64,${data.base64}`
        if (imgWrap) imgWrap.style.display = 'block'
        return true
      }
      if (imgWrap) imgWrap.style.display = 'none'
      const pcText = String(data.text || '')
      if (!pcText || pcText === lastSyncedClipText) return false

      lastSyncedClipText = pcText
      updateClipPreview(pcText, '🖥→📱 已自动同步到手机（直接粘贴）')
      if (isNativeApp() && typeof window.QLinkBridge.writeClipboard === 'function') {
        window.QLinkBridge.writeClipboard(pcText)
        if (!silent) showToast('电脑剪贴板已同步到手机，可直接粘贴', 2200)
      } else if (navigator.clipboard?.writeText) {
        try { await navigator.clipboard.writeText(pcText) } catch {}
      }
      return true
    } catch {
      return false
    } finally {
      autoClipBusy = false
    }
  }

  // Called natively by Android QLinkMainActivity when phone clipboard changes or app resumes
  window.__qlinkPhoneClipboardChanged = function (text) {
    if (!autoClipEnabled) return
    const clean = String(text || '')
    if (!clean || clean === lastSyncedClipText) return
    pushPhoneClipboardToPc(clean, false)
  }

  const autoClipChk = document.getElementById('chk-m-clip-auto')
  if (autoClipChk) {
    autoClipChk.addEventListener('change', () => {
      autoClipEnabled = Boolean(autoClipChk.checked)
      try { localStorage.setItem(STORAGE_AUTOCLIP_KEY, autoClipEnabled ? '1' : '0') } catch {}
      const st = document.getElementById('m-clip-auto-status')
      if (st) {
        st.textContent = autoClipEnabled
          ? '电脑复制 → 自动写入手机直接粘贴；手机复制 → 自动传给电脑 Ctrl+V'
          : '已暂停自动同步（可随时重新开启，或使用下方手动同步）'
      }
      showToast(autoClipEnabled ? '已开启自动双向剪贴板同步' : '已暂停自动同步', 2000)
    })
  }

  document.getElementById('btn-m-clip-sync-now')?.addEventListener('click', async () => {
    if (!lastSnapshot) return showToast('电脑当前离线，请先连接在线电脑')
    // First check phone clipboard; if different from last synced, push to PC; otherwise pull from PC
    let phoneText = ''
    if (isNativeApp() && typeof window.QLinkBridge.readClipboard === 'function') {
      try { phoneText = window.QLinkBridge.readClipboard() || '' } catch {}
    }
    if (phoneText && phoneText !== lastSyncedClipText) {
      const ok = await pushPhoneClipboardToPc(phoneText, false)
      if (ok) return
    }
    const pulled = await pullPcClipboardToPhone(false)
    if (!pulled) showToast('两端剪贴板已保持一致', 1800)
  })

  // Manual fallback controls (inside collapsible details)
  document.getElementById('btn-m-clip-pull')?.addEventListener('click', async () => {
    lastSyncedClipText = ''
    const ok = await pullPcClipboardToPhone(false)
    if (!ok) showToast('电脑剪贴板为空或暂不可达')
  })

  document.getElementById('btn-m-clip-push')?.addEventListener('click', async () => {
    const text = document.getElementById('m-clip-text').value
    if (!text) return showToast('请先输入要发送的文字')
    lastSyncedClipText = ''
    const ok = await pushPhoneClipboardToPc(text, false)
    if (!ok) showToast('发送失败，请检查电脑连接')
  })

  document.getElementById('btn-m-clip-paste-phone')?.addEventListener('click', async () => {
    let text = ''
    if (isNativeApp() && typeof window.QLinkBridge.readClipboard === 'function') {
      try { text = window.QLinkBridge.readClipboard() || '' } catch {}
    } else if (navigator.clipboard?.readText) {
      try { text = await navigator.clipboard.readText() } catch {}
    }
    if (!text) return showToast('手机剪贴板为空或未授权读取')
    document.getElementById('m-clip-text').value = text
    showToast('已读取手机剪贴板内容')
  })

  document.getElementById('btn-m-clip-copy')?.addEventListener('click', async () => {
    const text = document.getElementById('m-clip-text').value
    if (!text) return showToast('没有可复制的内容')
    if (isNativeApp() && typeof window.QLinkBridge.writeClipboard === 'function') {
      if (window.QLinkBridge.writeClipboard(text)) {
        return showToast('已复制到手机剪贴板')
      }
    }
    try {
      await navigator.clipboard.writeText(text)
      showToast('已复制到手机剪贴板')
    } catch {
      document.getElementById('m-clip-text').select()
      document.execCommand('copy')
      showToast('已复制到手机剪贴板')
    }
  })

  document.getElementById('btn-m-clip-clear')?.addEventListener('click', () => {
    document.getElementById('m-clip-text').value = ''
    document.getElementById('m-clip-img-wrap').style.display = 'none'
  })

  // --- QR Code Pairing (supports adding / switching multiple PCs) ---
  async function startNativeQrScan() {
    if (!isNativeApp() || typeof window.QLinkBridge.scanQrCode !== 'function') {
      // Browser fallback: toggle pairing input panel so user can paste a new pairing code
      const authPanel = document.getElementById('m-auth-panel')
      if (authPanel) {
        authPanel.style.display = authPanel.style.display === 'none' ? 'block' : 'none'
      }
      return
    }
    try {
      const res = await callNative('scanQrCode', [], 120000)
      if (!res || !res.ok) {
        if (!res?.canceled) showToast(res?.error || '扫码失败')
        return
      }
      const parsed = parsePairingInput(res.text)
      if (!parsed || !parsed.token || (!parsed.baseUrl && !parsed.lanUrl)) {
        return showToast('二维码格式无效，请扫描电脑端 QLink 设置页的绑定二维码', 4500)
      }
      upsertGateway(parsed, true)
      persistConfig()
      hotUpdateChecked = false
      showToast(`已绑定并切换到电脑：${parsed.hostName || activeBaseUrl}`)
      await refreshSnapshot()
    } catch (err) {
      showToast(err?.message || '扫码失败')
    }
  }

  document.getElementById('btn-m-scan-qr')?.addEventListener('click', startNativeQrScan)
  document.getElementById('btn-m-scan-top')?.addEventListener('click', startNativeQrScan)
  document.getElementById('btn-m-offline-scan')?.addEventListener('click', startNativeQrScan)
  document.getElementById('btn-m-offline-retry')?.addEventListener('click', () => {
    refreshSnapshot()
    showToast('正在重新连接...', 1500)
  })

  // --- Silent Hot Update Check (Native APK only) ---
  async function checkNativeHotUpdateOnce() {
    if (hotUpdateChecked || !isNativeApp() || typeof window.QLinkBridge.checkHotUpdate !== 'function') return
    const base = getApiBase()
    if (!base || !mobileToken) return
    hotUpdateChecked = true
    try {
      const res = await callNative('checkHotUpdate', [base, mobileToken, nativeConfig.certSha256 || ''], 60000)
      if (res && res.ok && res.updated) {
        showToast(`控制台已热更新至 v${res.version || '最新'}，正在刷新...`, 3500)
      }
    } catch {}
  }

  // --- Snapshot & Auth ---
  async function refreshSnapshot(silent = false) {
    if (refreshInFlight && silent) return
    refreshInFlight = true
    try {
    const statusEl = document.getElementById('m-gateway-status')
    const authPanel = document.getElementById('m-auth-panel')
    const offlineBanner = document.getElementById('m-offline-banner')

    if (!mobileToken || (isNativeApp() && !getApiBase())) {
      statusEl.textContent = isNativeApp() ? '请扫码绑定电脑端 QLink' : '未绑定安全令牌'
      authPanel.style.display = 'block'
      if (offlineBanner) offlineBanner.style.display = 'none'
      return
    }
    authPanel.style.display = 'none'

    try {
      const { status, data } = await apiFetch('/api/snapshot')
      if (status === 401 || status === 429) {
        statusEl.textContent = data.error || '配对密钥已过期，请重新扫码'
        if (status === 401) authPanel.style.display = 'block'
        if (offlineBanner) offlineBanner.style.display = 'none'
        if (!silent) showToast(data.error || '配对密钥校验失败')
        return
      }
      if (!data.ok) throw new Error(data.error || '获取状态失败')

      lastSnapshot = data
      if (offlineBanner) offlineBanner.style.display = 'none'
      allDevices = [
        ...(data.localDevice ? [data.localDevice] : []),
        ...(Array.isArray(data.devices) ? data.devices : []),
      ]
      try {
        localStorage.setItem(STORAGE_SNAP_KEY, JSON.stringify(data))
      } catch {}
      // 自动同步电脑端的 EasyTier 房间密钥与本机虚拟内网地址，便于手机在 4G/5G 下免路由器直连全部电脑
      let cfgDirty = false
      if (data.easytierConfig && data.easytierConfig.roomName) {
        const nextEt = JSON.stringify(data.easytierConfig)
        if (JSON.stringify(nativeConfig.easytierConfig || null) !== nextEt) {
          nativeConfig.easytierConfig = data.easytierConfig
          cfgDirty = true
        }
      }
      if (data.localDevice?.virtualIp) {
        const nextVipUrl = `https://${data.localDevice.virtualIp}:47996`
        if (nativeConfig.vipUrl !== nextVipUrl) {
          nativeConfig.vipUrl = nextVipUrl
          const activeGw = (nativeConfig.gateways || []).find((g) => g.id === nativeConfig.activeGatewayId)
          if (activeGw) activeGw.vipUrl = nextVipUrl
          cfgDirty = true
        }
      }
      if (cfgDirty) persistConfig()
      refreshMeshStatusUi()
      const hostLabel = data.localDevice?.name || nativeConfig.hostName || '已连接'
      statusEl.textContent = `已连接 ${hostLabel} · 加密通道`
      hydrateDeviceSelectors()
      renderDevices(false)
      renderBoundHostsSettings()
      checkNativeHotUpdateOnce()
    } catch {
      lastSnapshot = null
      statusEl.textContent = '暂未连上电脑 · 已显示离线缓存'
      if (offlineBanner) offlineBanner.style.display = 'block'
      try {
        const cached = JSON.parse(localStorage.getItem(STORAGE_SNAP_KEY) || 'null')
        if (cached) {
          allDevices = [
            ...(cached.localDevice ? [{ ...cached.localDevice, online: false }] : []),
            ...(Array.isArray(cached.devices) ? cached.devices.map((d) => ({ ...d, online: false })) : []),
          ]
          hydrateDeviceSelectors()
          renderDevices(true)
          return
        }
      } catch {}
      renderDevices(true)
    }
    } finally {
      refreshInFlight = false
    }
  }

  document.getElementById('btn-m-save-token').addEventListener('click', () => {
    const val = document.getElementById('m-token-input').value.trim()
    if (!val) return showToast('请粘贴配对码 (qlink://pair...) 或安全令牌')
    const parsed = parsePairingInput(val)
    if (!parsed || !parsed.token) {
      return showToast('配对码格式无效，请检查后重试')
    }
    if (isNativeApp() && !parsed.baseUrl && !parsed.lanUrl) {
      return showToast('手机 App 请粘贴完整配对码 (qlink://pair...) 或点击上方扫码绑定', 4500)
    }
    upsertGateway(parsed, true)
    persistConfig()
    hotUpdateChecked = false
    refreshSnapshot()
  })

  document.getElementById('btn-m-refresh').addEventListener('click', () => {
    refreshSnapshot()
    showToast('已刷新状态', 1500)
  })

  // Show native QR scan buttons when running inside QLink Android APK
  if (isNativeApp()) {
    const topScan = document.getElementById('btn-m-scan-top')
    const cardScan = document.getElementById('btn-m-scan-qr')
    if (topScan) topScan.style.display = 'inline-flex'
    if (cardScan) cardScan.style.display = 'block'
    refreshMeshStatusUi()
    const meshBtn = document.getElementById('btn-m-mesh-toggle')
    if (meshBtn) {
      meshBtn.addEventListener('click', async () => {
        const st = getMeshStatusSafe()
        if (st.running) {
          meshBtn.disabled = true
          meshBtn.textContent = '断开中...'
          try {
            await callNative('stopMeshVpn', [], 8000)
            showToast('已关闭跨网直连通道')
          } catch {}
          refreshMeshStatusUi()
        } else {
          const res = await ensureMeshVpnRunning(false)
          if (res && res.running) {
            setTimeout(() => refreshSnapshot(true), 800)
          }
        }
      })
    }
  }

  // --- v4.0 Settings Tab: Overlay Preferences, Bound Hosts & In-App APK Updater ---
  let pendingApkUpdateInfo = null

  function initOverlaySettingsUi() {
    const chk = document.getElementById('chk-m-overlay-enabled')
    const sel = document.getElementById('sel-m-overlay-corner')
    if (!chk || !sel) return
    let enabled = false
    let corner = 'top-right'
    try {
      if (window.QLinkBridge && typeof window.QLinkBridge.getOverlaySettings === 'function') {
        const parsed = JSON.parse(window.QLinkBridge.getOverlaySettings() || '{}')
        enabled = Boolean(parsed.enabled)
        corner = parsed.corner === 'top-left' ? 'top-left' : 'top-right'
      } else {
        enabled = localStorage.getItem('qlink_overlay_enabled') === '1'
        corner = localStorage.getItem('qlink_overlay_corner') === 'top-left' ? 'top-left' : 'top-right'
      }
    } catch {}
    chk.checked = enabled
    sel.value = corner

    const saveOverlay = () => {
      const nextEnabled = Boolean(chk.checked)
      const nextCorner = sel.value === 'top-left' ? 'top-left' : 'top-right'
      try {
        localStorage.setItem('qlink_overlay_enabled', nextEnabled ? '1' : '0')
        localStorage.setItem('qlink_overlay_corner', nextCorner)
        if (window.QLinkBridge && typeof window.QLinkBridge.setOverlaySettings === 'function') {
          window.QLinkBridge.setOverlaySettings(nextEnabled, nextCorner)
        }
      } catch {}
      showToast(`串流浮窗已设为：${nextEnabled ? '默认开启' : '默认关闭'} · ${nextCorner === 'top-left' ? '左上角' : '右上角'}`)
    }
    chk.addEventListener('change', saveOverlay)
    sel.addEventListener('change', saveOverlay)
  }

  function renderBoundHostsSettings() {
    const listEl = document.getElementById('m-bound-hosts-list')
    if (!listEl) return
    const gws = Array.isArray(nativeConfig.gateways) ? nativeConfig.gateways : []
    if (!gws.length) {
      listEl.innerHTML = `<div class="m-empty-sm">暂无已绑定电脑，点击右上角「+ 扫码添加」</div>`
      return
    }
    listEl.innerHTML = gws.map((g) => {
      const isActive = g.id === nativeConfig.activeGatewayId
      const name = escapeHtml(g.hostName || g.baseUrl || g.lanUrl || '未命名主机')
      const addr = escapeHtml(g.lanUrl || g.baseUrl || '')
      const id = escapeHtml(g.id)
      return `
        <div class="m-bound-item ${isActive ? 'active' : ''}">
          <div class="m-bound-meta">
            <div class="m-bound-name">${name}${isActive ? ' · 当前' : ''}</div>
            <div class="m-bound-url">${addr}</div>
          </div>
          <div style="display:flex; gap:6px; flex-shrink:0;">
            ${!isActive ? `<button class="m-chip-btn" data-switch-gw="${id}">切换</button>` : ''}
            <button class="m-chip-btn" data-remove-gw="${id}">移除</button>
          </div>
        </div>
      `
    }).join('')
  }

  document.getElementById('m-bound-hosts-list')?.addEventListener('click', (e) => {
    const swBtn = e.target.closest('[data-switch-gw]')
    if (swBtn) {
      const id = swBtn.dataset.switchGw
      const found = (nativeConfig.gateways || []).find((g) => g.id === id)
      if (found) {
        upsertGateway(found, true)
        persistConfig()
        renderBoundHostsSettings()
        refreshSnapshot()
        showToast(`已切换到 ${found.hostName || '目标电脑'}`)
      }
      return
    }
    const rmBtn = e.target.closest('[data-remove-gw]')
    if (rmBtn) {
      const id = rmBtn.dataset.removeGw
      nativeConfig.gateways = (nativeConfig.gateways || []).filter((g) => g.id !== id)
      if (nativeConfig.activeGatewayId === id) {
        const next = nativeConfig.gateways[0] || null
        if (next) {
          upsertGateway(next, true)
        } else {
          nativeConfig.activeGatewayId = ''
          nativeConfig.baseUrl = ''
          nativeConfig.lanUrl = ''
          nativeConfig.token = ''
          mobileToken = ''
          activeBaseUrl = ''
        }
      }
      persistConfig()
      renderBoundHostsSettings()
      refreshSnapshot()
      showToast('已移除绑定主机')
    }
  })

  document.getElementById('btn-m-settings-scan')?.addEventListener('click', () => {
    document.getElementById('btn-m-scan-top')?.click()
  })

  function showApkUpdateBanner(info) {
    if (!info || !info.hasUpdate) return
    pendingApkUpdateInfo = info
    const banner = document.getElementById('m-apk-banner')
    const title = document.getElementById('m-apk-banner-title')
    const sub = document.getElementById('m-apk-banner-sub')
    const statusText = document.getElementById('m-apk-status-text')
    const installBtn = document.getElementById('btn-m-apk-install')
    if (title) title.textContent = `发现新版 QLink v${info.versionName || ''}`
    if (sub) sub.textContent = info.releaseNotes || '点击一键在线更新安装包'
    if (banner) banner.style.display = 'flex'
    if (statusText) statusText.textContent = `发现新版本 v${info.versionName || ''}（${formatBytes(info.size || 0)}），点击下方一键下载并覆盖安装。`
    if (installBtn) {
      installBtn.style.display = 'block'
      installBtn.textContent = `一键更新 v${info.versionName || ''}`
    }
  }

  window.__qlinkApkUpdateFound = function (jsonStr) {
    try {
      const info = JSON.parse(jsonStr || '{}')
      if (info && info.hasUpdate) showApkUpdateBanner(info)
    } catch {}
  }

  window.__qlinkApkProgress = function (jsonStr) {
    try {
      const ev = JSON.parse(jsonStr || '{}')
      const wrap = document.getElementById('m-apk-progress-wrap')
      const txt = document.getElementById('m-apk-progress-text')
      const fill = document.getElementById('m-apk-progress-fill')
      if (!wrap || !txt || !fill) return
      wrap.style.display = 'block'
      const pct = Math.max(0, Math.min(100, Number(ev.pct || 0)))
      fill.style.width = `${pct}%`
      txt.textContent = ev.message || `正在下载更新 (${pct}%)...`
    } catch {}
  }

  async function triggerCheckApkUpdate(manual = true) {
    const statusEl = document.getElementById('m-apk-status-text')
    const checkBtn = document.getElementById('btn-m-apk-check')
    if (!isNativeApp() || !window.QLinkBridge || typeof window.QLinkBridge.checkApkUpdate !== 'function') {
      if (manual) showToast('请在 Android 手机端 QLink App 内检查应用更新')
      return
    }
    if (manual && checkBtn) {
      checkBtn.disabled = true
      checkBtn.textContent = '检查中...'
    }
    try {
      const res = await callNative('checkApkUpdate', [Boolean(manual)], 20000)
      if (res && res.hasUpdate) {
        showApkUpdateBanner(res)
        if (manual) showToast(`发现新版 v${res.versionName}，可一键更新`)
      } else if (res && res.ok) {
        if (!res.throttled && statusEl) {
          statusEl.textContent = `当前已是最新版本 v${res.currentVersion || '4.0.0'}`
        }
        if (manual) showToast('当前已是最新版本')
      } else if (manual) {
        if (statusEl) statusEl.textContent = res?.error || '检查更新失败，请稍后重试'
        showToast(res?.error || '检查更新失败')
      }
    } catch (err) {
      if (manual) showToast(err.message || '检查更新超时')
    } finally {
      if (manual && checkBtn) {
        checkBtn.disabled = false
        checkBtn.textContent = '检查更新'
      }
    }
  }

  async function triggerDownloadAndInstallApk() {
    if (!isNativeApp() || !window.QLinkBridge || typeof window.QLinkBridge.downloadAndInstallApk !== 'function') {
      return showToast('当前环境不支持应用内安装')
    }
    const installBtn = document.getElementById('btn-m-apk-install')
    const bannerBtn = document.getElementById('btn-m-apk-banner-update')
    if (installBtn) { installBtn.disabled = true; installBtn.textContent = '下载中...' }
    if (bannerBtn) { bannerBtn.disabled = true; bannerBtn.textContent = '下载中...' }
    try {
      const res = await callNative('downloadAndInstallApk', [], 300000)
      if (res && res.ok) {
        showToast(res.message || '安装包校验通过，正在拉起系统安装...', 4500)
      } else {
        showToast(res?.error || '下载或校验失败，请重试', 4500)
      }
    } catch (err) {
      showToast(err.message || '下载更新失败')
    } finally {
      if (installBtn) { installBtn.disabled = false; installBtn.textContent = `一键更新 v${pendingApkUpdateInfo?.versionName || ''}` }
      if (bannerBtn) { bannerBtn.disabled = false; bannerBtn.textContent = '一键更新' }
    }
  }

  document.getElementById('btn-m-apk-check')?.addEventListener('click', () => triggerCheckApkUpdate(true))
  document.getElementById('btn-m-apk-install')?.addEventListener('click', () => triggerDownloadAndInstallApk())
  document.getElementById('btn-m-apk-banner-update')?.addEventListener('click', () => {
    document.querySelector('[data-mtab="settings"]')?.click()
    triggerDownloadAndInstallApk()
  })
  document.getElementById('btn-m-apk-banner-dismiss')?.addEventListener('click', () => {
    const b = document.getElementById('m-apk-banner')
    if (b) b.style.display = 'none'
  })

  function hydrateAppVersionTag() {
    const tag = document.getElementById('m-app-version-tag')
    if (!tag) return
    try {
      if (window.QLinkBridge && typeof window.QLinkBridge.getAppVersionInfo === 'function') {
        const info = JSON.parse(window.QLinkBridge.getAppVersionInfo() || '{}')
        if (info.versionName) {
          tag.textContent = `v${info.versionName} (${info.versionCode || 1})`
        }
      }
    } catch {}
  }

  // Boot
  initConfigAndToken()
  initOverlaySettingsUi()
  renderBoundHostsSettings()
  hydrateAppVersionTag()
  if (autoClipChk) autoClipChk.checked = autoClipEnabled
  refreshSnapshot()
  setTimeout(() => triggerCheckApkUpdate(false), 3500)
  setInterval(() => refreshSnapshot(true), 12000)
  // Auto pull PC clipboard to phone every 2.5s when foregrounded & online
  setInterval(() => {
    if (autoClipEnabled && lastSnapshot && !document.hidden) {
      pullPcClipboardToPhone(true)
    }
  }, 2500)

  // Notify Android M2 5-second watchdog that WebView bundle loaded cleanly
  try {
    if (window.QLinkBridge && typeof window.QLinkBridge.notifyAppReady === 'function') {
      window.QLinkBridge.notifyAppReady()
    }
    if (window.QLinkBridge && typeof window.QLinkBridge.notifyReady === 'function') {
      window.QLinkBridge.notifyReady()
    }
  } catch {}
})()
