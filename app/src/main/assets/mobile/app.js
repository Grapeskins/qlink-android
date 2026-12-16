(function () {
  const STORAGE_TOKEN_KEY = 'qlink_mobile_token'
  const STORAGE_CONFIG_KEY = 'qlink_mobile_config'
  const STORAGE_SNAP_KEY = 'qlink_mobile_cached_snapshot'

  let mobileToken = ''
  let nativeConfig = {
    baseUrl: '',
    lanUrl: '',
    token: '',
    certSha256: '',
    hostName: '',
  }
  let activeBaseUrl = ''
  let lastSnapshot = null
  let allDevices = []
  let bootTrackerTimer = null
  let bootTrackState = null
  let hotUpdateChecked = false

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

  function persistConfig() {
    const payload = {
      baseUrl: nativeConfig.baseUrl || '',
      lanUrl: nativeConfig.lanUrl || '',
      token: mobileToken || nativeConfig.token || '',
      certSha256: nativeConfig.certSha256 || '',
      hostName: nativeConfig.hostName || '',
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

    // 1. qlink://pair?h=...&lan=...&p=...&t=...&fp=...&n=...
    if (/^qlink:\/\/pair/i.test(text)) {
      try {
        const u = new URL(text.replace(/^qlink:\/\//i, 'https://'))
        const h = (u.searchParams.get('h') || '').trim()
        const lan = (u.searchParams.get('lan') || '').trim()
        const p = (u.searchParams.get('p') || '47996').trim()
        const t = (u.searchParams.get('t') || '').trim()
        const fp = (u.searchParams.get('fp') || '').replace(/:/g, '').trim().toLowerCase()
        const n = (u.searchParams.get('n') || '').trim()
        if (!t) return null
        const baseUrl = h ? `https://${h}:${p}` : (lan ? `https://${lan}:${p}` : '')
        const lanUrl = lan ? `https://${lan}:${p}` : ''
        return { baseUrl, lanUrl, token: t, certSha256: fp, hostName: n }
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

  function initConfigAndToken() {
    // 1. Native Android SharedPreferences config
    if (window.QLinkBridge && typeof window.QLinkBridge.loadConfigJson === 'function') {
      try {
        const raw = window.QLinkBridge.loadConfigJson()
        const parsed = JSON.parse(raw || '{}')
        if (parsed && typeof parsed === 'object') {
          nativeConfig = {
            baseUrl: String(parsed.baseUrl || '').replace(/\/+$/, ''),
            lanUrl: String(parsed.lanUrl || '').replace(/\/+$/, ''),
            token: String(parsed.token || '').trim(),
            certSha256: String(parsed.certSha256 || '').replace(/:/g, '').trim().toLowerCase(),
            hostName: String(parsed.hostName || '').trim(),
          }
          if (nativeConfig.token) mobileToken = nativeConfig.token
          activeBaseUrl = nativeConfig.baseUrl || nativeConfig.lanUrl || ''
        }
      } catch {}
    }

    // 2. Fallback to localStorage config
    if (!mobileToken || (isNativeApp() && !nativeConfig.baseUrl)) {
      try {
        const savedCfg = JSON.parse(localStorage.getItem(STORAGE_CONFIG_KEY) || '{}')
        if (savedCfg && typeof savedCfg === 'object') {
          nativeConfig = {
            baseUrl: nativeConfig.baseUrl || String(savedCfg.baseUrl || '').replace(/\/+$/, ''),
            lanUrl: nativeConfig.lanUrl || String(savedCfg.lanUrl || '').replace(/\/+$/, ''),
            token: nativeConfig.token || String(savedCfg.token || '').trim(),
            certSha256: nativeConfig.certSha256 || String(savedCfg.certSha256 || '').replace(/:/g, '').trim().toLowerCase(),
            hostName: nativeConfig.hostName || String(savedCfg.hostName || '').trim(),
          }
          if (!mobileToken && nativeConfig.token) mobileToken = nativeConfig.token
          if (!activeBaseUrl) activeBaseUrl = nativeConfig.baseUrl || nativeConfig.lanUrl || ''
        }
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
    const candidates = []
    if (activeBaseUrl) candidates.push(activeBaseUrl)
    if (nativeConfig.baseUrl && !candidates.includes(nativeConfig.baseUrl)) candidates.push(nativeConfig.baseUrl)
    if (nativeConfig.lanUrl && !candidates.includes(nativeConfig.lanUrl)) candidates.push(nativeConfig.lanUrl)

    if (!candidates.length) {
      throw new Error('未配置电脑网关地址，请先扫码绑定')
    }

    let lastErr = null
    for (const base of candidates) {
      const url = `${base.replace(/\/+$/, '')}${path}`
      const res = await callNative('apiRequest', [
        method,
        url,
        JSON.stringify(headers),
        bodyStr,
        nativeConfig.certSha256 || '',
      ])
      if (res && Number(res.status) > 0) {
        activeBaseUrl = base.replace(/\/+$/, '')
        let parsed = { ok: Boolean(res.ok), error: res.error || `HTTP ${res.status}` }
        if (res.body) {
          try { parsed = JSON.parse(res.body) } catch {}
        }
        return { status: Number(res.status), data: parsed }
      }
      lastErr = new Error(res?.error || '网关暂不可达')
    }
    throw lastErr || new Error('网关暂不可达')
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

  function launchStreamForDevice(deviceId) {
    const dev = allDevices.find((d) => d.id === deviceId)
    if (!dev) return
    const targetHost = dev.publicHost || dev.lanIps?.[0] || dev.virtualIp || ''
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
      showToast(`正在拉起 ${dev.name} 120FPS 串流引擎...`)
      return
    }
    if (window.QLinkBridge && typeof window.QLinkBridge.openNativeStream === 'function') {
      window.QLinkBridge.openNativeStream(targetHost || dev.name)
      showToast(`正在拉起 ${dev.name} 120FPS 串流引擎...`)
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

  // --- Bidirectional Clipboard ---
  document.getElementById('btn-m-clip-pull').addEventListener('click', async () => {
    const deviceId = document.getElementById('m-clip-device').value || 'local'
    try {
      const { status, data } = await apiFetch(`/api/clipboard?deviceId=${encodeURIComponent(deviceId)}`)
      if (status !== 200 || !data.ok) {
        return showToast(data.error || '读取电脑剪贴板失败')
      }
      const imgWrap = document.getElementById('m-clip-img-wrap')
      if (data.type === 'image' && data.base64) {
        document.getElementById('m-clip-img').src = `data:image/png;base64,${data.base64}`
        imgWrap.style.display = 'block'
        showToast('已拉取电脑剪贴板图片')
      } else {
        imgWrap.style.display = 'none'
        document.getElementById('m-clip-text').value = data.text || ''
        showToast(data.text ? '已读取电脑剪贴板文字' : '电脑剪贴板当前为空')
      }
    } catch {
      showToast('网关离线，无法读取电脑剪贴板')
    }
  })

  document.getElementById('btn-m-clip-push').addEventListener('click', async () => {
    const deviceId = document.getElementById('m-clip-device').value || 'local'
    const text = document.getElementById('m-clip-text').value
    if (!text) return showToast('请先输入要发送的文字')
    try {
      const { status, data } = await apiFetch(`/api/clipboard?deviceId=${encodeURIComponent(deviceId)}`, {
        method: 'POST',
        json: { type: 'text', text },
      })
      if (status === 200 && data.ok) {
        showToast('已发送到电脑剪贴板，直接在电脑按 Ctrl+V 粘贴')
      } else {
        showToast(data.error || '发送失败')
      }
    } catch {
      showToast('网关离线，无法发送到电脑剪贴板')
    }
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
    showToast('已粘贴手机剪贴板内容')
  })

  document.getElementById('btn-m-clip-copy').addEventListener('click', async () => {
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

  document.getElementById('btn-m-clip-clear').addEventListener('click', () => {
    document.getElementById('m-clip-text').value = ''
    document.getElementById('m-clip-img-wrap').style.display = 'none'
  })

  // --- QR Code Pairing ---
  async function startNativeQrScan() {
    if (!isNativeApp() || typeof window.QLinkBridge.scanQrCode !== 'function') {
      return showToast('请在 Android QLink App 中使用扫码绑定')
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
      nativeConfig = parsed
      mobileToken = parsed.token
      activeBaseUrl = parsed.baseUrl || parsed.lanUrl || ''
      persistConfig()
      hotUpdateChecked = false
      showToast(`已绑定电脑：${parsed.hostName || activeBaseUrl}`)
      await refreshSnapshot()
    } catch (err) {
      showToast(err?.message || '扫码失败')
    }
  }

  document.getElementById('btn-m-scan-qr')?.addEventListener('click', startNativeQrScan)
  document.getElementById('btn-m-scan-top')?.addEventListener('click', startNativeQrScan)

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
    const statusEl = document.getElementById('m-gateway-status')
    const authPanel = document.getElementById('m-auth-panel')

    if (!mobileToken || (isNativeApp() && !getApiBase())) {
      statusEl.textContent = isNativeApp() ? '请扫码绑定电脑端 QLink' : '未绑定安全令牌'
      authPanel.style.display = 'block'
      return
    }
    authPanel.style.display = 'none'

    try {
      const { status, data } = await apiFetch('/api/snapshot')
      if (status === 401 || status === 429) {
        statusEl.textContent = data.error || '令牌无效'
        if (status === 401) authPanel.style.display = 'block'
        if (!silent) showToast(data.error || '令牌校验失败')
        return
      }
      if (!data.ok) throw new Error(data.error || '获取状态失败')

      lastSnapshot = data
      allDevices = [
        ...(data.localDevice ? [data.localDevice] : []),
        ...(Array.isArray(data.devices) ? data.devices : []),
      ]
      try {
        localStorage.setItem(STORAGE_SNAP_KEY, JSON.stringify(data))
      } catch {}
      statusEl.textContent = `TLS 加密已连接 · v${data.appVersion || '3.4.0'}`
      hydrateDeviceSelectors()
      renderDevices(false)
      checkNativeHotUpdateOnce()
    } catch {
      lastSnapshot = null
      statusEl.textContent = '网关离线 · 已切换离线缓存模式'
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
    nativeConfig = parsed
    mobileToken = parsed.token
    activeBaseUrl = parsed.baseUrl || parsed.lanUrl || ''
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
  }

  // Boot
  initConfigAndToken()
  refreshSnapshot()
  setInterval(() => refreshSnapshot(true), 12000)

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
