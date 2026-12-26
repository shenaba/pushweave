import { labels } from './labels.js'
import { audiencePicker } from './audience.js'

const $ = id => document.getElementById(id)
const all = selector => document.querySelectorAll(selector)
const endpoint = new URL('ws', location.href)
endpoint.protocol = location.protocol === 'https:' ? 'wss:' : 'ws:'
$('url').textContent = endpoint.href

// Same-origin requests only. The language is the only setting persisted in the browser.
let lang = navigator.language.toLowerCase().startsWith('zh') ? 'zh' : 'en'
try {
  const preferred = localStorage.getItem('pushweave.language')
  if (preferred === 'zh' || preferred === 'en') lang = preferred
} catch {}
const t = key => labels[key][lang === 'zh' ? 0 : 1]
const time = ms => new Date(ms).toTimeString().slice(0, 8)
const audience = audiencePicker({ t, request, changed: controls, fail })
const local = ['localhost', '127.0.0.1', '[::1]'].includes(location.hostname)

let session = null
let view = 'live'
let visibleRows = 50
const expanded = new Set()
let sample = 0
let ready = false
let toastTimer
let errorKey
let renderPending = false
let activity = []
let unread = new Map()
const acknowledgements = new Map()
const state = () => session?.socket?.readyState === WebSocket.OPEN ? 'online' : session ? 'busy' : 'idle'

function element(tag, cls, text) {
  const el = document.createElement(tag)
  if (cls) el.className = cls
  if (text != null) el.textContent = text
  return el
}

function icon(name) {
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg')
  const use = document.createElementNS(svg.namespaceURI, 'use')
  use.setAttribute('href', '#' + name)
  svg.setAttribute('aria-hidden', 'true')
  svg.append(use)
  return svg
}

function button(text, fn, cls = '') {
  const b = element('button', cls, text)
  b.type = 'button'
  b.onclick = fn
  return b
}

function toast(text) {
  clearTimeout(toastTimer)
  $('toast').textContent = text
  $('toast').hidden = false
  toastTimer = setTimeout(() => { $('toast').hidden = true }, 2600)
}

function error(key) {
  errorKey = key
  $('alert').hidden = !key
  $('alert').textContent = key ? t(key) : ''
}

async function copy(text) {
  try {
    await navigator.clipboard.writeText(text)
    toast(t('copied'))
  } catch {
    toast(t('copyFailed'))
  }
}

function language(value) {
  lang = value
  document.documentElement.lang = lang === 'zh' ? 'zh-CN' : 'en'
  document.title = t('title') + ' · PushWeave'
  for (const code of ['zh', 'en']) $(code).setAttribute('aria-pressed', String(lang === code))
  all('[data-t]').forEach(el => { el.textContent = t(el.dataset.t) })
  all('[data-label]').forEach(el => {
    el.title = t(el.dataset.label)
    el.setAttribute('aria-label', el.title)
  })
  $('help').setAttribute('aria-label', t('guide'))
  $('sample').setAttribute('aria-label', t('as'))
  $('username').setAttribute('aria-label', t('as'))
  $('feed').setAttribute('aria-label', t(view))
  if (sample !== null) fill(sample)
  error(errorKey)
  audience.render()
  controls()
  render()
}

function fill(index) {
  sample = index
  $('subject').value = t('title' + index)
  $('body').value = t('body' + index)
  $('kind').value = ['NOTICE', 'ALERT', 'REVIEW'][index]
  count()
}

function count() {
  $('length').textContent = $('body').value.length + ' / 2000'
}

function controls() {
  const mode = $('mode').value
  const status = state()
  const jwt = mode === 'jwt'
  const demo = mode === 'demo'
  document.body.dataset.state = status
  $('status').textContent = t(status)
  $('secretBox').hidden = demo
  $('secretLabel').textContent = t(jwt ? 'token' : 'key')
  $('secret').placeholder = t(jwt ? 'tokenHint' : 'keyHint')
  $('identity').hidden = jwt
  $('sample').hidden = !demo
  $('username').hidden = demo
  for (const key of ['mode', 'sample', 'username', 'secret']) $(key).disabled = !ready || !!session
  $('connect').disabled = !ready
  $('connect').replaceChildren(icon(status === 'idle' ? 'plug' : 'power'),
    t(status === 'online' ? 'disconnect' : status === 'busy' ? 'cancel' : 'connect'))
  $('audience').disabled = !!session?.sending
  $('send').disabled = status !== 'online' || jwt || !!session?.sending || !audience.target
  $('send').querySelector('span').textContent = t(session?.sending ? 'sending' : 'send')
  $('sendHint').hidden = !jwt
  $('sendHint').textContent = t('restricted')
  $('ping').disabled = status !== 'online'
  $('refreshInbox').disabled = status !== 'online'
  $('sent').textContent = session?.sent || 0
  $('received').textContent = session?.received || 0
}

async function request(path, credential, body, signal) {
  const headers = {}
  if (credential) headers.Authorization = 'Bearer ' + credential
  if (body) headers['Content-Type'] = 'application/json'
  const response = await fetch(path, {
    method: body ? 'POST' : 'GET', headers, body: JSON.stringify(body), signal,
    redirect: 'error', cache: 'no-store', credentials: 'omit'
  })
  if (!response.ok) throw new Error(response.status === 401 ? 'denied' : response.status === 400 ? 'invalid' : 'failed')
  return response.json()
}

function fail(current, problem) {
  if (session !== current) return
  const key = ['invalid', 'denied'].includes(problem.message) ? problem.message : 'failed'
  if (key === 'denied' || !current.started) disconnect()
  error(key)
}

function disconnect(reason) {
  const previous = session
  session = null
  if (previous) {
    for (const key of ['connectTimer','clock','heartbeat','pongTimer','refreshTimer']) clearTimeout(previous[key])
    previous.abort.abort()
    previous.socket?.close()
    previous.admin = previous.token = ''
  }
  $('secret').value = ''
  $('duration').textContent = '00:00:00'
  $('latency').textContent = ''
  activity = []
  audience.clear()
  expanded.clear()
  visibleRows = 50
  $('toast').hidden = true
  unread.clear()
  acknowledgements.forEach(item => clearTimeout(item.timer))
  acknowledgements.clear()
  controls()
  render()
  error(reason)
}

async function connect(event) {
  event.preventDefault()
  if (session) return disconnect()
  const mode = $('mode').value
  const secret = $('secret').value.trim()
  const userId = mode === 'demo' ? $('sample').value : $('username').value.trim()
  if (mode === 'admin' && !userId) return error('needUser')
  if (mode !== 'demo' && !secret) return error(mode === 'admin' ? 'needKey' : 'needToken')

  const current = {
    mode, userId, admin: mode === 'admin' ? secret : '', abort: new AbortController(),
    sent: 0, received: 0, revision: 0
  }
  session = current
  error()
  controls()
  current.connectTimer = setTimeout(() => {
    if (session === current) disconnect('cannotConnect')
  }, 12000)
  try {
    if (mode === 'jwt') {
      current.token = secret
      await request('message/msg/getUnreadMessages', secret, undefined, current.abort.signal)
    } else {
      const result = await request(mode === 'demo' ? 'playground/token' : 'message/token',
        current.admin, { userId }, current.abort.signal)
      current.token = result.data.token
    }
    if (session !== current) return
    const address = new URL(endpoint)
    address.searchParams.set('token', current.token)
    const ws = current.socket = new WebSocket(address)
    ws.onopen = () => {
      if (session !== current) return ws.close()
      clearTimeout(current.connectTimer)
      current.started = Date.now()
      current.clock = setInterval(() => {
        $('duration').textContent = new Date(Date.now() - current.started).toISOString().slice(11, 19)
      }, 1000)
      current.heartbeat = setInterval(() => ping(false), 30000)
      audience.load(current)
      controls()
      render()
      refresh()
    }
    ws.onmessage = event => { if (session === current) receive(event.data) }
    ws.onclose = () => { if (session === current) disconnect(current.started ? 'offline' : 'cannotConnect') }
  } catch (problem) {
    fail(current, problem)
  }
}

function ping(manual = true) {
  if (state() !== 'online' || session.pingStart) return
  const current = session
  current.manualPing = manual
  current.pingStart = performance.now()
  current.socket.send('PING')
  $('latency').textContent = '…'
  current.pongTimer = setTimeout(() => {
    current.pingStart = null
    $('latency').textContent = ''
    toast(t('slow'))
  }, 8000)
}

async function publish(event) {
  event.preventDefault()
  const current = session
  if (state() !== 'online' || current.mode === 'jwt' || current.sending) return
  const target = audience.target
  if (!target) return
  const message = {
    type: $('kind').value, title: $('subject').value.trim(), body: $('body').value.trim(),
    requireAck: $('require').checked
  }
  if (!message.title || !message.body) return error('needText')
  if (target.scope === 'company') {
    if (!await audience.confirmCompany(message.title)) return
    if (current !== session || target !== audience.target || state() !== 'online') return
  }
  current.sending = true
  error()
  controls()
  try {
    const demo = current.mode === 'demo'
    const route = target.scope === 'company' && !demo ? 'matched/allow-all' : target.scope
    const { data } = await request((demo ? 'playground' : 'message') + '/send/' + route,
      demo ? current.token : current.admin, { ...target.filters, message }, current.abort.signal)
    if (session !== current) return
    current.sent++
    const item = {kind: 'out', scope: target.scope, filters: target.filters,
      message: { ...message, id: data.id }, raw: data}
    log(item)
    if (view !== 'live' || matchMedia('(max-width: 940px)').matches) toast(outgoingLabel(item))
  } catch (problem) {
    fail(current, problem)
  } finally {
    current.sending = false
    if (current === session) controls()
  }
}

function log(item) {
  activity.unshift({ ...item, at: Date.now() })
  if (activity.length > 100) activity.pop()
  scheduleRender()
}

function receive(data) {
  if (data === 'PONG') {
    if (session.pingStart) {
      const delay = Math.round(performance.now() - session.pingStart)
      $('latency').textContent = delay + ' ms'
      if (session.manualPing) toast('PONG · ' + delay + ' ms')
      session.pingStart = null
      clearTimeout(session.pongTimer)
    }
    return
  }
  if (data === 'INVALID_COMMAND') return error('failed')
  let frame
  try { frame = JSON.parse(data) } catch { return error('failed') }
  if (frame.type === 'ACK_RECEIPT' && !frame.id) {
    const item = acknowledgements.get(frame.messageId)
    if (!item) return
    clearTimeout(item.timer)
    item.status = frame.acknowledged ? 'confirmed' : 'absent'
    item.receipt = frame
    item.at = Date.now()
    if (!$('auto').checked) toast(t(frame.acknowledged ? 'ackReceived' : 'noPending'))
    scheduleRender()
    return
  }
  if (!frame.id) return
  session.received++
  $('received').textContent = session.received
  log({ kind: 'in', message: frame })
  if (frame.requireAck) {
    track(frame)
    if ($('auto').checked) acknowledge(frame)
  }
  // Coalesce bursts of replayed frames. The server's unread policy can exclude types.
  clearTimeout(session.refreshTimer)
  session.refreshTimer = setTimeout(refresh, 120)
}

function track(message) {
  if (!acknowledgements.has(message.id)) {
    acknowledgements.set(message.id, { kind: 'ack', message, status: 'pending', at: Date.now() })
    if (acknowledgements.size > 500) {
      const oldest = acknowledgements.keys().next().value
      clearTimeout(acknowledgements.get(oldest).timer)
      acknowledgements.delete(oldest)
    }
  }
  return acknowledgements.get(message.id)
}

function acknowledge(message) {
  if (state() !== 'online') return error('offline')
  const item = track(message)
  if (!['pending', 'uncertain'].includes(item.status)) return
  item.status = 'submitted'
  session.socket.send(JSON.stringify({ type: 'ACK', id: message.id, receipt: true }))
  item.timer = setTimeout(() => {
    item.status = 'uncertain'
    scheduleRender()
  }, 8000)
  scheduleRender()
}

async function refresh() {
  if (state() !== 'online') return
  const current = session
  const revision = ++current.revision
  try {
    const { data } = await request('message/msg/getUnreadMessages', current.token, undefined, current.abort.signal)
    if (current !== session || revision !== current.revision) return
    unread = new Map(data.map(message => [message.id, message]))
    scheduleRender()
  } catch (problem) { fail(current, problem) }
}

async function markRead(id) {
  const current = session
  if (state() !== 'online') return
  try {
    await request('message/msg/markAsRead', current.token, { msgIds: [id] }, current.abort.signal)
    if (current !== session) return
    unread.delete(id)
    toast(t('marked'))
    render()
    refresh()
  } catch (problem) { fail(current, problem) }
}

function eventRow(item) {
  const { kind, message, at } = item
  const outgoing = kind === 'out'
  const ack = acknowledgements.get(message.id)
  const row = element('article', 'event ' + kind)
  const badge = element('span', 'badge')
  badge.append(icon(outgoing ? 'up' : kind === 'ack' ? 'checks' : 'down'))
  const content = element('div')
  const summary = element('div', 'summary')
  const label = outgoing ? outgoingLabel(item) : kind === 'ack' ? t('acks') : t('incoming')
  summary.append(element('strong', '', label), element('em', '', message.type))
  if (!outgoing && unread.has(message.id)) summary.append(element('span', '', t('unreadTag')))
  const stamp = element('time', '', time(item.receipt?.time ?? at))
  stamp.title = new Date(item.receipt?.time ?? at).toLocaleString(lang)
  summary.append(stamp)
  content.append(summary, element('h3', '', message.title || t('fallback')))
  if (message.body && kind !== 'ack') content.append(element('p', '', message.body))
  const actions = element('div', 'actions')
  const id = button(message.id.slice(0, 8), () => copy(message.id))
  id.title = t('copyId') + ' · ' + message.id
  id.append(icon('copy'))
  if (outgoing && (item.scope !== 'users' || item.filters.users.length > 1)) {
    const details = Object.entries(item.filters).map(([field, values]) =>
      t(field) + ' · ' + (Array.isArray(values) ? values.join(', ') : values))
    content.append(element('div', 'audience-summary', details.join('  /  ')))
  }
  const key = view + ':' + kind + ':' + message.id
  const raw = element('pre')
  function showJson(open) {
    raw.hidden = !open
    if (open) raw.textContent = JSON.stringify(item.receipt || item.raw || message, null, 2)
    show.setAttribute('aria-expanded', String(open))
  }
  const show = button('JSON', () => {
    if (raw.hidden) expanded.add(key)
    else expanded.delete(key)
    showJson(raw.hidden)
  })
  showJson(expanded.has(key))
  show.title = t('viewJson')
  actions.append(id, show)
  if (!outgoing && message.requireAck) {
    if (ack && !['uncertain', 'pending'].includes(ack.status)) {
      actions.append(element('span', ack.status === 'confirmed' ? 'good' : 'waiting', t(ack.status)))
    } else {
      if (kind === 'ack') actions.append(element('span', 'waiting', t(item.status)))
      actions.append(button(t(ack?.status === 'uncertain' ? 'retryAck' : 'ack'), () => acknowledge(message), 'link'))
    }
  }
  if (!outgoing && unread.has(message.id)) actions.append(button(t('read'), () => markRead(message.id), 'link'))
  content.append(actions, raw)
  row.append(badge, content)
  return row
}

function scheduleRender() {
  if (renderPending) return
  renderPending = true
  requestAnimationFrame(() => {
    renderPending = false
    render()
  })
}

function render() {
  all('[data-view]').forEach(el => el.setAttribute('aria-pressed', String(view === el.dataset.view)))
  $('feed').setAttribute('aria-label', t(view))
  $('clear').hidden = view !== 'live'
  $('clear').disabled = !activity.length
  $('refreshInbox').hidden = view !== 'unread'
  for (const [key, count] of [['unreadCount', unread.size], ['ackCount', acknowledgements.size]]) {
    $(key).textContent = count
    $(key).classList.toggle('hot', count > 0)
  }
  const feed = $('feed')
  let rows = activity
  if (view === 'unread') rows = Array.from(unread.values(), message => ({kind: 'in', message, at: message.time}))
  if (view === 'acks') rows = Array.from(acknowledgements.values()).reverse()
  if (rows.length) {
    feed.replaceChildren(...rows.slice(0, visibleRows).map(eventRow))
    if (rows.length > visibleRows) {
      feed.append(button(t('more'), () => { visibleRows += 50; render() }, 'link more'))
    }
  } else {
    const [heading, hint] = state() !== 'online' ? ['waiting','start'] :
      view === 'live' ? ['listening','listeningHint'] :
      view === 'acks' ? ['ackEmpty','ackHint'] : ['inboxEmpty','inboxHint']
    const empty = element('div', 'empty')
    const img = element('img')
    img.alt = ''
    img.src = 'empty.svg'
    empty.append(img, element('h3', '', t(heading)), element('p', '', t(hint)))
    feed.replaceChildren(empty)
  }
}

function drawRibbon() {
  const group = $('threads')
  for (const band of [0, 1]) {
    for (let i = 0; i < 38; i++) {
      const path = document.createElementNS(group.namespaceURI, 'path')
      const d = band ? 'M0 110 C210 245 260 ' + (105 - 3 * i) + ' 395 ' + (95 - 1.7 * i)
        + ' S615 ' + (205 + 1.7 * i) + ' 825 ' + (22 - 2.7 * i)
        : 'M0 85 C240 -60 270 ' + (200 + 2 * i) + ' 455 ' + (113 + .95 * i)
        + ' S635 ' + (-35 + 3.7 * i) + ' 820 ' + (69 + 2.5 * i)
      path.setAttribute('d', d)
      path.setAttribute('stroke', band ? 'url(#violet)' : 'url(#ribbon)')
      path.setAttribute('opacity', .3 + .55 * Math.abs(Math.cos(i / 12)))
      path.setAttribute('stroke-width', .85)
      group.append(path)
    }
  }
}

function outgoingLabel(item) {
  if (item.scope === 'users' && item.filters.users.length === 1) return t('outgoing') + ' → ' + item.filters.users[0]
  const count = t(item.scope === 'company' ? 'companyCount' : 'groupCount').replace('{n}', item.raw.recipients)
  return t('outgoing') + ' · ' + count
}

async function setup() {
  drawRibbon()
  $('connection').onsubmit = connect
  $('composer').onsubmit = publish
  $('copyUrl').onclick = () => copy(endpoint.href)
  $('help').onclick = () => $('guide').showModal()
  $('close').onclick = () => $('guide').close()
  $('ping').onclick = () => ping()
  $('mode').onchange = () => {
    $('secret').value = ''
    error()
    controls()
  }
  $('refreshInbox').onclick = refresh
  $('clear').onclick = () => { activity = []; render() }
  $('example').onclick = () => fill(((sample ?? -1) + 1) % 3)
  for (const key of ['body', 'subject', 'kind']) $(key).oninput = () => { sample = null; count() }
  for (const code of ['zh','en']) $(code).onclick = () => {
    try { localStorage.setItem('pushweave.language', code) } catch {}
    language(code)
  }
  all('[data-view]').forEach(el => el.onclick = () => {
    view = el.dataset.view
    visibleRows = 50
    render()
    $('feed').scrollTop = 0
    if (view === 'unread') refresh()
  })
  language(lang)
  let demo = false
  try { demo = (await request('playground/config')).demo } catch { error('failed') }
  for (const option of [...$('mode').options]) {
    if ((option.value === 'demo' && !demo) || (option.value === 'admin' && (!local || demo))) option.remove()
  }
  $('mode').value = demo ? 'demo' : local ? 'admin' : 'jwt'
  ready = true
  controls()
  window.addEventListener('pagehide', () => disconnect())
}

setup()
