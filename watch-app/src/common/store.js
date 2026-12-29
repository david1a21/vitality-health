/*
 * 元气健康 · 手表端数据内核（Xiaomi Vela 快应用 / Redmi Watch 5）
 *  - 通过 @service.health 读取：心率(实时/静息/今日高低)、步数、卡路里、血氧、压力、睡眠（分期/时段）
 *  - 本地存储近 14 天每日快照 + 今日心率采样点 + 放松训练记录
 *  - 通过 @system.interconnect 与 Android 手机端「元气健康」双向同步（分片 + ACK + 退避重试）
 *  - 只读手表真实健康数据；读不到就如实显示空状态和失败原因，绝不填假数据
 */
import storage from '@system.storage'
import vibrator from '@system.vibrator'
import interconnect from '@system.interconnect'
import device from '@system.device'
// 1.3.2 起不再从快应用直接调用 @service.health：Redmi Watch 5 上并发读取会拖慢/拖死健康服务，容易卡死或重启
// 数据统一由手机端从「小米运动健康」云端读取后经 interconnect 推送
const health = null
const LOCAL_HEALTH_ENABLED = false

const KEY = 'vitality_watch_v1'
// 仅用于无健康传感器的模拟器做空状态 UI 自测的构建开关；正式包必须为 false
const HEALTH_DISABLED = false

const DT = { HR: 0, HR_STEP: 1, HR_REST: 2, STAND: 3, INTENSE: 4, STEPS: 5, SPO2: 6, DIST: 7, KCAL: 8, STRESS: 9, WALK_SPEED: 10, SLEEP_UNIT: 11, SLEEP_STAGES: 12, SLEEP_STATUS: 13 }
const DEFAULT_SETTINGS = { vibe: true, stepGoal: 8000, relaxSec: 120 }
const MAX_DAYS = 14
const MAX_HR = 220

function pad(n) { return String(n).padStart(2, '0') }
function dkey(d) { return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate()) }
function todayKey() { return dkey(new Date()) }
function dayOffset(n) { const d = new Date(); d.setHours(12, 0, 0, 0); d.setDate(d.getDate() + n); return d }
function uid() { return Date.now().toString(36) + Math.random().toString(36).slice(2, 6) }
function clamp(v, a, b) { return Math.min(b, Math.max(a, v)) }
function num(v) { if (typeof v === 'number') return isFinite(v) ? v : 0; if (typeof v === 'string' && v !== '') { const n = Number(v); return isFinite(n) ? n : 0 } return 0 }

function blankDay(day) {
  return { day, hrLast: 0, hrMin: 0, hrMax: 0, resting: 0, steps: 0, kcal: 0, spo2: 0, spo2Min: 0, stress: 0, stressMax: 0, sleep: null, relax: 0, updated: 0 }
}

/* ---------- 评分与分析（与手机端 app.js 同一套算法） ---------- */
function sleepScore(sl) {
  if (!sl || !(sl.dur > 0)) return null
  let s = 100
  const h = sl.dur / 3600
  if (h < 7) s -= (7 - h) * 12
  else if (h > 9) s -= (h - 9) * 6
  if (sl.deep > 0) {
    const r = sl.deep / sl.dur
    if (r < 0.13) s -= 9
    else if (r < 0.18) s -= 4
  }
  if (sl.rem > 0) {
    const r = sl.rem / sl.dur
    if (r < 0.12) s -= 5
  }
  if (sl.awake > 0) {
    const a = sl.awake / 60
    if (a > 35) s -= 8
    else if (a > 15) s -= 4
  }
  if (sl.start) {
    const d = new Date(sl.start)
    const m = d.getHours() * 60 + d.getMinutes()
    // 21:00 为 0，越晚入睡扣越多（23:30=150 起扣，封顶 12）
    const bed = (m + 1440 - 21 * 60) % 1440
    if (bed > 150 && bed < 600) s -= Math.min(12, (bed - 150) / 10)
  }
  return Math.round(clamp(s, 30, 100))
}

function heartLevel(v) {
  if (!v) return { label: '暂无', color: '#8fa5a8' }
  if (v < 50) return { label: '偏低', color: '#6cc8ff' }
  if (v <= 100) return { label: '正常', color: '#5ee0b0' }
  if (v <= 120) return { label: '偏快', color: '#ffc65c' }
  return { label: '明显偏快', color: '#ff7a72' }
}

function restingScore(v) {
  if (!v) return null
  if (v >= 50 && v <= 75) return 100
  if (v < 50) return Math.round(clamp(100 - (50 - v) * 4, 40, 100))
  return Math.round(clamp(100 - (v - 75) * 4, 30, 100))
}

function spo2Level(v) {
  if (!v) return { label: '暂无', color: '#8fa5a8' }
  if (v >= 95) return { label: '正常', color: '#5ee0b0' }
  if (v >= 90) return { label: '偏低', color: '#ffc65c' }
  return { label: '需注意', color: '#ff7a72' }
}

function stressLevel(v) {
  if (v == null || v <= 0) return { label: '暂无', color: '#8fa5a8' }
  if (v < 30) return { label: '放松', color: '#5ee0b0' }
  if (v < 60) return { label: '正常', color: '#6cc8ff' }
  if (v < 80) return { label: '中等', color: '#ffc65c' }
  return { label: '偏高', color: '#ff7a72' }
}

function dayScore(day, goal) {
  if (!day || !day.updated) return { score: null, grade: '', parts: [] }
  const parts = []
  const ss = sleepScore(day.sleep)
  if (ss != null) parts.push({ key: 'sleep', name: '睡眠', score: ss, weight: 45 })
  const hs = restingScore(day.resting) != null ? restingScore(day.resting) : (day.hrLast ? (day.hrLast >= 50 && day.hrLast <= 100 ? 92 : day.hrLast > 100 ? 66 : 78) : null)
  if (hs != null) parts.push({ key: 'heart', name: '心率', score: hs, weight: 20 })
  if (day.steps > 0) {
    const g = goal || 8000
    parts.push({ key: 'steps', name: '活动', score: Math.round(clamp((day.steps / g) * 100, 10, 100)), weight: 20 })
  }
  const vp = []
  if (day.spo2Min || day.spo2) {
    const sp = day.spo2Min || day.spo2
    vp.push(sp >= 95 ? 100 : sp >= 90 ? 60 + (sp - 90) * 8 : 40)
  }
  if (day.stress > 0) vp.push(clamp(100 - day.stress * 0.75, 35, 100))
  if (vp.length) {
    const vs = vp.reduce((a, b) => a + b, 0) / vp.length
    parts.push({ key: 'vitals', name: '血氧压力', score: Math.round(vs), weight: 15 })
  }
  if (!parts.length) return { score: null, grade: '', parts: [] }
  let sw = 0, sum = 0
  parts.forEach(p => { sum += p.score * p.weight; sw += p.weight })
  const score = Math.round(sum / sw)
  const grade = score >= 90 ? '状态很棒' : score >= 75 ? '状态不错' : score >= 60 ? '还算平稳' : '需要调整'
  return { score, grade, parts }
}

function sleepAdvice(sl) {
  if (!sl || !(sl.dur > 0)) return '昨晚还没有睡眠记录，睡前记得戴好手表。'
  const h = sl.dur / 3600
  if (h < 6) return '昨晚只睡了 ' + h.toFixed(1) + ' 小时，今天午间补个 20 分钟小睡，晚上尽量 23:00 前上床。'
  if (h < 7) return '睡眠略少（' + h.toFixed(1) + ' 小时），今晚提前半小时放下手机试试。'
  if (h > 9.5) return '睡得偏久（' + h.toFixed(1) + ' 小时），规律比时长更重要，尽量固定起床时间。'
  if (sl.deep > 0 && sl.deep / sl.dur < 0.13) return '深睡占比偏低，睡前 1 小时别刷题到太兴奋，可以做个 2 分钟深呼吸。'
  if (sl.awake > 0 && sl.awake > 1800) return '夜里醒来时间偏长，检查一下手表是否戴得太松、房间是否太亮或太吵。'
  return '睡得很稳，继续保持这个作息。'
}


/* ---------- 元气护航：手表端原创分析（能量银行 / 睡眠债 / 精力地图 / 预警雷达） ---------- */
function sleepStartHour(sl) {
  if (!sl || !sl.start) return null
  const d = new Date(sl.start)
  let h = d.getHours() + d.getMinutes() / 60
  if (h < 12) h += 24
  return h
}

/* 单日能量收支：睡眠与恢复回充，基础/活动/压力/熬夜消耗 */
function energyOfDay(d) {
  if (!d || !d.updated) return null
  const sl = d.sleep
  const h = sl && sl.dur > 0 ? sl.dur / 3600 : 0
  let incSleep = 0
  if (h > 5.5) incSleep = clamp(Math.round((h - 5.5) * 16), 0, 44)
  let incRest = 0
  if (d.resting > 0) incRest += clamp(Math.round((62 - d.resting) * 1.0), -8, 8)
  if (d.stress > 0) incRest += clamp(Math.round((55 - d.stress) * 0.2), -8, 8)
  const base = 12
  const spendAct = Math.round(num(d.steps) / 1000 * 1.6)
  const spendStress = Math.round(num(d.stress) * 0.12)
  let late = 0
  const sh = sleepStartHour(sl)
  if (sh != null) late = clamp(Math.round((sh - 23) * 60 / 15), 0, 8)
  const spend = base + spendAct + spendStress + late
  return { incSleep, incRest, income: incSleep + incRest, base, spendAct, spendStress, late, spend, net: incSleep + incRest - spend }
}

function energyBank() {
  const list = []
  for (let i = 9; i >= 0; i--) {
    const k = dkey(dayOffset(-i))
    const d = store.db.days[k]
    if (!d || !d.updated) continue
    const e = energyOfDay(d)
    if (e) list.push({ k, e })
  }
  let bal = 60
  const hist = []
  for (let i = Math.max(0, list.length - 10); i < list.length; i++) {
    bal = clamp(bal + list[i].e.net, 0, 100)
    hist.push({ k: list[i].k, net: list[i].e.net, bal })
  }
  const today = energyOfDay(store.day())
  return { today, hist: hist.slice(-7), bal: list.length ? bal : null, n: list.length }
}

/* 近 7 天睡眠债：相对 7.5 小时目标，多睡最多抵一半且每天最多抵 30 分钟 */
function sleepDebt() {
  const goal = 450
  const days = store.lastDays(7)
  let sec = 0, valid = 0
  days.forEach(d => {
    if (!d.sleep || !(d.sleep.dur > 0)) return
    valid++
    const diff = goal * 60 - d.sleep.dur
    if (diff > 0) sec += diff
    else sec -= Math.min(-diff * 0.5, 1800)
  })
  const debtH = Math.max(0, sec / 3600)
  const extraMin = Math.round(Math.min(debtH, 1.5) * 20)
  let bedMin = ((7 * 60 - goal - extraMin) % 1440 + 1440) % 1440
  const bh = Math.floor(bedMin / 60), bm = Math.round(bedMin % 60)
  const bedTxt = pad((bm >= 60 ? (bh + 1) % 24 : bh)) + ':' + pad(bm >= 60 ? 0 : bm)
  const label = valid === 0 ? '暂无数据' : debtH <= 1 ? '基本不欠' : debtH <= 3 ? '轻度欠睡' : debtH <= 6 ? '明显欠睡' : '严重欠睡'
  const color = valid === 0 ? '#8fa5a8' : debtH <= 1 ? '#5ee0b0' : debtH <= 6 ? '#ffc65c' : '#ff7a72'
  const totalH = (goal + extraMin) / 60
  return { valid, debtH, label, color, extraMin, bedTxt, totalH, goalH: 7.5 }
}

/* 今日精力地图：按小时平均心率对比静息心率，给出高能/平稳/低谷 */
function rhythmToday() {
  const tk = todayKey()
  const day = store.day()
  const rest = day.resting || 60
  const sums = [], cnts = []
  for (let z = 0; z < 24; z++) { sums.push(0); cnts.push(0) }
  const samples = store.db.hrDay === tk ? (store.db.hr || []) : []
  samples.forEach(s => {
    const h = new Date(s.t).getHours()
    if (h >= 0 && h < 24 && s.v >= 30 && s.v <= 220) { sums[h] += s.v; cnts[h]++ }
  })
  const cells = [], stateOf = [], hourAvg = []
  for (let h = 0; h < 24; h++) {
    let st = 'none'
    const av = cnts[h] ? Math.round(sums[h] / cnts[h]) : 0
    hourAvg[h] = av
    if (cnts[h]) st = av >= rest + 14 ? 'hi' : av <= rest - 1 ? 'lo' : 'mid'
    stateOf[h] = st
    cells.push(st === 'hi' ? '#5ee0b0' : st === 'lo' ? '#ffc65c' : st === 'mid' ? '#3d7ea6' : '#1b2b30')
  }
  // 连续时段合并（只合并已有采样的连续小时）
  const runs = []
  let cur = null
  for (let h = 0; h < 24; h++) {
    const st = stateOf[h]
    if (cur !== null && st === cur.st) continue
    cur = st
    if (st !== 'hi' && st !== 'lo') continue
    const start = h
    let e = h + 1
    while (e < 24 && stateOf[e] === st) e++
    runs.push({ st, s: start, e, len: e - start })
    h = e - 1
  }
  const fmtRun = (r) => (pad(r.s) + '–' + pad(r.e % 24))
  const hiRuns = runs.filter(r => r.st === 'hi' && r.len >= 2).sort((a, b) => b.len - a.len).slice(0, 3).sort((a, b) => a.s - b.s)
  const loRuns = runs.filter(r => r.st === 'lo' && r.len >= 2).sort((a, b) => b.len - a.len).slice(0, 3).sort((a, b) => a.s - b.s)
  const hiTxt = hiRuns.length ? hiRuns.map(fmtRun).join(' · ') : '--'
  const loTxt = loRuns.length ? loRuns.map(fmtRun).join(' · ') : '--'
  // 当前状态取最近一次采样
  let latest = 0
  for (let i = samples.length - 1; i >= 0; i--) { if (samples[i] && samples[i].v > 0) { latest = samples[i].v; break } }
  let curSt = 'none'
  if (latest) curSt = latest >= rest + 14 ? 'hi' : latest <= rest - 1 ? 'lo' : 'mid'
  const curTxt = curSt === 'hi' ? '高能' : curSt === 'lo' ? '低谷' : curSt === 'mid' ? '平稳' : '--'
  const curColor = curSt === 'hi' ? '#5ee0b0' : curSt === 'lo' ? '#ffc65c' : curSt === 'mid' ? '#6cc8ff' : '#8fa5a8'
  const curAdvice = curSt === 'hi' ? '现在高能：适合做数学压轴题、英语阅读' : curSt === 'lo' ? '现在低谷：适合背单词、整理错题或休息' : curSt === 'mid' ? '现在平稳：适合刷题、整理错题' : '还没有今日心率采样'
  return { cells, hiTxt, loTxt, curSt, curTxt, curColor, curAdvice, rest, latest }
}

/* 身体预警雷达：多天信号交叉扫描，返回需要留意的条目（最多 4 条） */
function radarSignals() {
  const days = store.lastDays(7).filter(d => d.updated > 0)
  const today = store.day()
  if (days.length < 2) return { enough: false, items: [], level: 'info' }
  const items = []
  const goal = store.db.settings.stepGoal || 8000
  // 静息心率：最新一天 vs 前 3 天均值
  const rd = days.filter(d => d.resting > 0)
  if (rd.length >= 3) {
    const latest = rd[rd.length - 1].resting
    const prev = rd.slice(Math.max(0, rd.length - 4), rd.length - 1)
    const avg = prev.reduce((a, b) => a + b.resting, 0) / prev.length
    const diff = Math.round(latest - avg)
    if (diff >= 3) items.push({ lv: diff >= 5 ? 'red' : 'amber', text: '静息心率比前几天高 ' + diff + ' bpm' })
  }
  // 近 3 天平均睡眠
  const sl = days.filter(d => d.sleep && d.sleep.dur > 0).slice(-3)
  if (sl.length >= 2) {
    const avgH = sl.reduce((a, b) => a + b.sleep.dur, 0) / sl.length / 3600
    if (avgH < 6.8) items.push({ lv: avgH < 6 ? 'red' : 'amber', text: '近 3 天睡眠平均 ' + avgH.toFixed(1) + ' 小时，偏短' })
  }
  // 近 3 天平均压力
  const st = days.filter(d => d.stress > 0).slice(-3)
  if (st.length >= 2) {
    const avgS = Math.round(st.reduce((a, b) => a + b.stress, 0) / st.length)
    if (avgS >= 55) items.push({ lv: avgS >= 70 ? 'red' : 'amber', text: '近 3 天压力均值 ' + avgS + '，偏高' })
  }
  // 血氧
  const sp = today.spo2Min || today.spo2
  if (sp && sp <= 94) items.push({ lv: sp <= 93 ? 'red' : 'amber', text: '今日最低血氧 ' + sp + '%，偏低' })
  // 连续 2 天太晚睡
  const nights = days.filter(d => d.sleep && d.sleep.start).slice(-2)
  if (nights.length >= 2) {
    const late = nights.filter(d => (sleepStartHour(d.sleep) || 0) >= 23.75).length
    if (late >= 2) items.push({ lv: 'amber', text: '连续 2 天 23:45 后才入睡' })
  }
  // 今日步数过低（仅傍晚后判断，避免上午误报）
  const nowH = new Date().getHours()
  if (nowH >= 18 && today.steps > 0 && today.steps < goal * 0.5) items.push({ lv: 'amber', text: '今日步数不到目标的一半' })
  const level = items.some(x => x.lv === 'red') ? 'red' : items.length ? 'amber' : 'good'
  return { enough: true, items: items.slice(0, 4), level }
}

/* ---------- Store ---------- */
const store = {
  DT, sleepScore, heartLevel, spo2Level, stressLevel, dayScore, sleepAdvice, restingScore,
  energyOfDay, energyBank, sleepDebt, rhythmToday, radarSignals, sleepStartHour,
  db: null,
  ready: false,
  connected: false,
  sending: false,
  syncMsg: '',
  syncedAt: 0,
  pendingReq: '',
  dirty: false,
  outbox: [],
  // 实时心率
  rtOn: false,
  rtVal: 0,
  rtLeft: 0,
  rtErr: '',
  // 健康读取状态
  healthErr: '',
  healthOkAt: 0,
  healthBusy: false,
  healthDiag: {},
  _refreshing: false,
  _refreshingCbs: [],
  _healthTimer: null,
  _subs: [],
  _conn: null,
  _ackTimer: null,
  _retryTimer: null,
  _sendTimer: null,
  _rtTimer: null,
  _rtSubbed: false,
  _flushTimer: null,
  _cloudTimer: null,
  _failCount: 0,
  // 设备屏幕信息（多机型适配：手表 / 圆屏 / 方屏 / 胶囊手环）
  ui: { w: 432, h: 514, shape: 'rect', type: 'watch', dpr: 2, model: '', isBand: false, dh: 514, dw: 432, scale: 1, cls: 'sh-rect', bandCls: 'band-rect' },
  _uiProbing: false,
  _uiReady: false,
  _uiCbs: [],

  /* 探测屏幕形状与尺寸：把物理像素换算成 designWidth=432 的设计坐标高度 */
  probeUi(cb) {
    if (store._uiReady) { if (cb) cb(store.ui); return }
    if (cb) store._uiCbs.push(cb)
    if (store._uiProbing) return
    store._uiProbing = true
    const finish = () => {
      store._uiProbing = false
      store._uiReady = true
      const list = store._uiCbs || []
      store._uiCbs = []
      list.forEach(f => { try { f(store.ui) } catch (e) {} })
      store.emit()
    }
    try {
      device.getInfo({
        success: (ret) => {
          ret = ret || {}
          const px = (v) => { const n = parseFloat(v); return isFinite(n) && n > 0 ? Math.round(n) : 0 }
          const w = px(ret.screenWidth) || 432
          const h = px(ret.screenHeight) || 514
          let shape = ret.screenShape || 'rect'
          if (shape === 'rect' && ret.screenShape && /circle|round/i.test('' + ret.screenShape)) shape = 'circle'
          if (shape === 'rect' && w === h) shape = 'circle'
          const type = ret.deviceType || 'watch'
          const isBand = type === 'band' || shape === 'pill-shaped' || (w <= 280 && h >= 400)
          const dh = Math.max(360, Math.round(432 * h / w))
          store.ui = {
            w: w, h: h, shape: shape, type: type, model: ret.model || '', dpr: num(ret.screenDensity) || 2,
            isBand: isBand, dh: dh, dw: 432, scale: w / 432,
            cls: shape === 'circle' ? 'sh-circle' : shape === 'pill-shaped' ? 'sh-pill' : 'sh-rect',
            bandCls: shape === 'pill-shaped' ? 'band-pill' : 'band-rect'
          }
          finish()
        },
        fail: () => { finish() }
      })
    } catch (e) { finish() }
  },

  /* ---------- 生命周期 ---------- */
  load(cb) {
    store.probeUi()
    if (store.ready) { if (cb) cb(); return }
    if (store._loading) { if (cb) store._loading.push(cb); return }
    store._loading = []
    if (cb) store._loading.push(cb)
    const finish = () => {
      const list = store._loading || []
      store._loading = null
      list.forEach(f => { try { f() } catch (e) {} })
    }
    storage.get({
      key: KEY,
      default: '',
      success: (raw) => {
        let saved = null
        try { saved = raw ? JSON.parse(raw) : null } catch (e) { saved = null }
        store.db = store._normalize(saved)
        store.ready = true
        store._ensureFocusTimer()
        store.save()
        store._net()
        finish()
      },
      fail: () => {
        store.db = store._normalize(null)
        store.ready = true
        store._ensureFocusTimer()
        store.save()
        store._net()
        finish()
      }
    })
  },

  /* 节流刷新：15 秒内不重复读健康服务 */
  refreshHealthThrottled(ms, force) {
    const gap = ms == null ? 15000 : ms
    if (!force && Date.now() - (store._lastRefresh || 0) < gap) return
    store.refreshHealth()
  },

  _normalize(saved) {
    const s = Object.assign({}, DEFAULT_SETTINGS, (saved && saved.settings) || {})
    // 旧版本默认开着「演示数据」，会把假记录持久化；升级到 v2 一律清掉假数据、只认真实数据
    delete s.demo
    s.stepGoal = clamp(Math.round(num(s.stepGoal)) || 8000, 2000, 30000)
    s.relaxSec = clamp(Math.round(num(s.relaxSec)) || 120, 60, 300)
    const oldV = saved ? (saved.v || 1) : 2
    const days = {}
    if (saved && oldV >= 2 && saved.days && typeof saved.days === 'object') {
      Object.keys(saved.days).forEach(k => {
        const d = saved.days[k]
        if (!d || !/^\d{4}-\d{2}-\d{2}$/.test(k)) return
        const b = blankDay(k)
        Object.keys(b).forEach(f => { if (f !== 'sleep' && typeof d[f] === 'number') b[f] = d[f] })
        if (d.sleep && d.sleep.dur > 0) b.sleep = d.sleep
        b.updated = num(d.updated)
        days[k] = b
      })
    }
    const hr = []
    if (oldV >= 2 && saved && saved.hrDay && Array.isArray(saved.hr)) {
      saved.hr.forEach(x => { if (x && x.t > 0 && x.v > 0) hr.push({ t: x.t, v: x.v }) })
    }
    return {
      v: 2,
      settings: s,
      days,
      hrDay: (oldV >= 2 && saved && saved.hrDay) || todayKey(),
      hr: hr.slice(-MAX_HR),
      relaxLog: Array.isArray(saved && saved.relaxLog) ? saved.relaxLog.slice(-40) : [],
      focusLog: (saved && Array.isArray(saved.focusLog)) ? saved.focusLog.filter(x => x && x.id && x.ts && x.min > 0).slice(-60) : [],
      focusActive: (saved && saved.focusActive && saved.focusActive.endAt > 0 && saved.focusActive.min > 0) ? saved.focusActive : null,
      dirty: !!(saved && saved.dirty),
      syncedAt: (saved && saved.syncedAt) || 0,
      updatedAt: (saved && saved.updatedAt) || 0
    }
  },

  save() {
    if (!store.db) return
    store.db.updatedAt = Date.now()
    try { storage.set({ key: KEY, value: JSON.stringify(store.db) }) } catch (e) { console.log('[元气] save fail', e) }
  },

  subscribe(fn) { store._subs.push(fn) },
  unsubscribe(fn) { store._subs = store._subs.filter(x => x !== fn) },
  emit() { store._subs.forEach(fn => { try { fn() } catch (e) { console.log('[元气] emit err', e) } }) },

  vib(mode) {
    if (!store.db || store.db.settings.vibe === false) return
    try { vibrator.vibrate({ mode: mode || 'short' }) } catch (e) {}
  },

  /* ---------- 日期与每日记录 ---------- */
  day(day) { return (store.db && store.db.days[day || todayKey()]) || blankDay(day || todayKey()) },
  ensureDay(k) {
    if (!store.db.days[k]) store.db.days[k] = blankDay(k)
    return store.db.days[k]
  },
  _rollDay() {
    const tk = todayKey()
    if (store.db.hrDay !== tk) { store.db.hrDay = tk; store.db.hr = [] }
    const keys = Object.keys(store.db.days).sort()
    while (keys.length > MAX_DAYS) { delete store.db.days[keys.shift()] }
  },
  /* 最近 n 天（从旧到新，含今天，缺的补空） */
  lastDays(n) {
    const out = []
    for (let i = n - 1; i >= 0; i--) {
      const k = dkey(dayOffset(-i))
      out.push(store.db.days[k] ? store.db.days[k] : blankDay(k))
    }
    return out
  },

  /* ---------- 健康数据读取 ---------- */
  _pick(res, dt) {
    // 兼容多种返回形态： [{dataType, data:{value,timeStamp}}] / [{dataType, value, timeStamp}] / 单对象
    if (!res) return null
    const arr = Array.isArray(res) ? res : [res]
    for (let i = 0; i < arr.length; i++) {
      const it = arr[i]
      if (!it) continue
      if (it.dataType != null && Number(it.dataType) !== dt) continue
      const d = (it.data && typeof it.data === 'object') ? it.data : it
      if (d.value === undefined || d.value === null) continue
      const ts = num(d.timeStamp || d.timestamp || it.timeStamp || it.timestamp || Date.now())
      return { value: d.value, ts: ts || Date.now() }
    }
    return null
  },

  _get(types, cb) {
    if (!health || typeof health.getRecentSamples !== 'function') { cb(null, '健康服务不可用'); return }
    try {
      health.getRecentSamples({
        dataTypes: types,
        success: (res) => { cb(res, '') },
        fail: (e) => { cb(null, (e && (e.message || e.data)) || '读取失败') }
      })
    } catch (e) {
      cb(null, (e && (e.message || e)) + '')
    }
  },

  _stat(dt, st, cb) {
    if (HEALTH_DISABLED) { cb(null); return }
    if (!health || typeof health.getTodayStatistic !== 'function') { cb(null); return }
    try {
      health.getTodayStatistic({
        dataType: dt, statisticType: st,
        success: (r) => {
          if (!r) { cb(null); return }
          const v = (r.value !== undefined && r.value !== null) ? r.value : (r.data && r.data.value)
          cb(typeof v === 'number' ? v : (v != null && isFinite(Number(v)) ? Number(v) : null))
        },
        fail: () => cb(null)
      })
    } catch (e) { cb(null) }
  },

  /* 睡眠解析：优先分期(12) 其次时段(11) */
  _parseSleep(res) {
    let stages = null, unit = null
    if (res) {
      const arr = Array.isArray(res) ? res : [res]
      arr.forEach(it => {
        if (!it) return
        const dt = it.dataType != null ? Number(it.dataType) : -1
        const d = (it.data && typeof it.data === 'object') ? it.data : it
        const v = d.value
        if (!v) return
        if (dt === DT.SLEEP_STAGES || Array.isArray(v)) stages = v
        else if (dt === DT.SLEEP_UNIT || (v && (v.enterSleep || v.exitSleep))) unit = v
      })
    }
    const sl = { dur: 0, deep: 0, light: 0, rem: 0, awake: 0, start: 0, end: 0 }
    if (stages && stages.length) {
      const list = stages.slice().sort((a, b) => num(a.enterTimeStamp) - num(b.enterTimeStamp))
      for (let i = 0; i < list.length; i++) {
        const cur = list[i]
        const st = num(cur.enterTimeStamp)
        const en = list[i + 1] ? num(list[i + 1].enterTimeStamp) : (num(cur.exitTimeStamp) || (st + 5 * 60000))
        const dur = Math.max(0, Math.round((en - st) / 1000))
        if (!sl.start) sl.start = st
        if (en > sl.end) sl.end = en
        const type = num(cur.sleepType)
        if (type === 1) sl.deep += dur
        else if (type === 2) sl.light += dur
        else if (type === 3) sl.rem += dur
        else if (type === 4) sl.awake += dur
        else sl.light += dur
      }
      sl.dur = sl.deep + sl.light + sl.rem
    } else if (unit) {
      let s = 0, e = 0
      if (Array.isArray(unit)) {
        unit.forEach(u => { if (u && u.enterSleep) { const a = num(u.enterSleep), b = num(u.exitSleep); if (!s || a < s) s = a; if (b > e) e = b } })
      } else { s = num(unit.enterSleep); e = num(unit.exitSleep) }
      if (s && e && e > s) { sl.start = s; sl.end = e; sl.dur = Math.round((e - s) / 1000) }
    }
    if (!sl.dur) return null
    sl.score = sleepScore(sl)
    return sl
  },

  /* 读取真实健康数据：逐项读取，某一项不支持/失败不影响其它项；全程 8 秒超时兜底 */
  _errText(e) {
    if (!e) return ''
    if (typeof e === 'string') return e
    const code = e.code != null ? e.code : (e.errorCode != null ? e.errorCode : (e.errCode != null ? e.errCode : ''))
    const msg = e.message || e.msg || e.data || e.error || ''
    if (msg && code !== '') return String(msg) + '（' + code + '）'
    return String(msg || code || '未知错误')
  },

  _getOne(dt, cb) {
    if (HEALTH_DISABLED) { cb(null, '模拟器没有健康传感器'); return }
    if (!health || typeof health.getRecentSamples !== 'function') { cb(null, '当前系统没有健康服务接口'); return }
    let called = false
    const ok = (res) => { if (called) return; called = true; cb(res, '') }
    const no = (e) => { if (called) return; called = true; cb(null, store._errText(e) || '读取失败') }
    try {
      health.getRecentSamples({ dataTypes: [dt], success: ok, fail: no })
    } catch (e) { no(e) }
  },

  _readSleep(cb) {
    store._getOne(DT.SLEEP_STAGES, (res, err) => {
      let sl = res ? store._parseSleep(res) : null
      if (sl) { cb(sl, ''); return }
      store._getOne(DT.SLEEP_UNIT, (res2, err2) => {
        let sl2 = res2 ? store._parseSleep(res2) : null
        if (sl2) cb(sl2, '')
        else cb(null, err2 || err || '')
      })
    })
  },

  refreshHealth(cb) {
    if (!store.db) { if (cb) cb(); return }
    if (!LOCAL_HEALTH_ENABLED) {
      // 不再访问手表健康服务：避免真机并发调用导致卡死/重启
      store.healthBusy = false
      store.healthErr = ''
      store.healthDiag = {}
      store._lastRefresh = Date.now()
      store.emit()
      if (cb) cb()
      return
    }
    if (store._refreshing) { if (cb) store._refreshingCbs.push(cb); return }
    store._refreshing = true
    store._refreshingCbs = cb ? [cb] : []
    store._lastRefresh = Date.now()
    store.healthBusy = true
    store.healthErr = ''
    store._rollDay()
    const tk = todayKey()
    const day = store.ensureDay(tk)
    const diag = { hr: '', resting: '', steps: '', kcal: '', spo2: '', stress: '', sleep: '', hrMax: '', hrMin: '' }
    let remaining = 9
    let finished = false
    let anyOk = false
    let firstErr = ''

    const finish = () => {
      if (finished) return
      finished = true
      if (store._healthTimer) { clearTimeout(store._healthTimer); store._healthTimer = null }
      store.healthBusy = false
      store._refreshing = false
      store.healthDiag = diag
      if (anyOk) {
        day.updated = Date.now()
        store.healthOkAt = Date.now()
        store.healthErr = ''
        store.dirty = true
      } else {
        store.healthErr = firstErr || '手表健康服务没有返回数据'
      }
      store.save()
      store.emit()
      if (anyOk && store.scheduleSync) store.scheduleSync(1200)
      const cbs = store._refreshingCbs || []
      store._refreshingCbs = []
      cbs.forEach(f => { try { f() } catch (e) {} })
    }
    const doneOne = () => { remaining--; if (remaining <= 0) finish() }
    const noteFail = (key, msg) => { diag[key] = msg || '暂时读不到'; if (!firstErr) firstErr = msg || '' }

    const readOne = (key, dt, apply) => {
      store._getOne(dt, (res, err) => {
        if (finished) return
        if (err) { noteFail(key, err); doneOne(); return }
        const p = store._pick(res, dt)
        if (!p || !(Number(p.value) > 0)) { diag[key] = '手表还没有这项记录'; doneOne(); return }
        apply(p)
        doneOne()
      })
    }

    readOne('hr', DT.HR, (p) => { store._putHr(day, Math.round(num(p.value)), p.ts); anyOk = true })
    readOne('resting', DT.HR_REST, (p) => { day.resting = Math.round(num(p.value)); anyOk = true })
    readOne('steps', DT.STEPS, (p) => { day.steps = Math.max(day.steps, Math.round(num(p.value))); anyOk = true })
    readOne('kcal', DT.KCAL, (p) => { day.kcal = Math.max(day.kcal, Math.round(num(p.value))); anyOk = true })
    readOne('spo2', DT.SPO2, (p) => {
      const v = Math.round(num(p.value))
      if (v > 0 && v <= 100) { day.spo2 = v; if (!day.spo2Min || v < day.spo2Min) day.spo2Min = v; anyOk = true }
    })
    readOne('stress', DT.STRESS, (p) => {
      const v = Math.round(num(p.value))
      if (v > 0 && v <= 100) { day.stress = v; if (v > day.stressMax) day.stressMax = v; anyOk = true }
    })

    // 睡眠：官方 health 接口在手表端对快应用基本未开放，尝试后仍无数据就如实提示
    store._readSleep((sl, err) => {
      if (finished) return
      if (sl) { day.sleep = sl; anyOk = true; diag.sleep = '' }
      else { diag.sleep = err ? ('未开放/读取失败：' + err) : '手表未向快应用开放睡眠数据'; if (!firstErr) firstErr = diag.sleep }
      doneOne()
    })

    // 今日心率最高 / 最低
    store._stat(DT.HR, 2, (v) => {
      if (finished) return
      if (v && v > 0) { day.hrMax = Math.max(day.hrMax, Math.round(v)); anyOk = true }
      else diag.hrMax = '暂无'
      doneOne()
    })
    store._stat(DT.HR, 3, (v) => {
      if (finished) return
      if (v && v > 0) { day.hrMin = day.hrMin ? Math.min(day.hrMin, Math.round(v)) : Math.round(v); anyOk = true }
      else diag.hrMin = '暂无'
      doneOne()
    })

    store._healthTimer = setTimeout(() => {
      if (finished) return
      Object.keys(diag).forEach(k => { if (!diag[k]) diag[k] = '读取超时' })
      if (!firstErr) firstErr = '读取超时，请确认手表健康服务正常后重试'
      finish()
    }, 8000)
    store.emit()
  },

  _putHr(day, v, ts) {
    if (!(v >= 30 && v <= 220)) return
    if (!day.hrMin || v < day.hrMin) day.hrMin = v
    if (v > day.hrMax) day.hrMax = v
    day.hrLast = v
    const hr = store.db.hr
    const last = hr[hr.length - 1]
    const t = ts || Date.now()
    if (!last || t - last.t >= 60000 || last.v !== v) {
      hr.push({ t, v })
      if (hr.length > MAX_HR) hr.splice(0, hr.length - MAX_HR)
    }
  },

  /* 手动记一次心率（实时测量 / 演示） */
  recordHr(v) {
    if (!(v >= 30 && v <= 220)) return
    store._rollDay()
    const day = store.ensureDay(todayKey())
    store._putHr(day, Math.round(v), Date.now())
    day.updated = Date.now()
    store.markDirty()
    store.save()
    store.emit()
  },

  markDirty(ms) {
    store.dirty = true
    store.db.dirty = true
    store.save()
    store.scheduleSync(ms == null ? 1500 : ms)
  },

  /* ---------- 实时心率测量 ---------- */
  startRealtime() {
    if (!LOCAL_HEALTH_ENABLED) {
      store.rtOn = false
      store.rtErr = '数据由手机端读取后同步到手表；请在手机「元气健康」立即读取'
      store.emit()
      return
    }
    if (store.rtOn) return
    store.rtOn = true
    store.rtVal = 0
    store.rtErr = ''
    store.rtLeft = 30
    store._rtSubbed = false
    if (HEALTH_DISABLED) {
      store.rtOn = false
      store.rtErr = '模拟器没有心率传感器，请在手表上实测'
      store.emit()
      return
    }
    if (health && typeof health.subscribeSample === 'function') {
      const onVal = (r) => {
        let v = 0
        if (r) {
          const d = (r.data && typeof r.data === 'object') ? r.data : r
          v = num(d.value !== undefined ? d.value : r.value)
        }
        if (v >= 30 && v <= 220) { store.rtVal = Math.round(v); store.rtErr = ''; store.emit() }
      }
      const onFail = (e) => {
        store.rtErr = '无法启动实时测量：' + (store._errText(e) || '系统未响应')
        store.emit()
      }
      try {
        // 官方文档两种写法都有（callback / success），两个都传确保各版本 Vela 都能回调
        health.subscribeSample({ dataType: DT.HR, callback: onVal, success: onVal, fail: onFail })
        store._rtSubbed = true
      } catch (e) {
        store.rtErr = '无法启动实时测量：' + ((e && (e.message || e)) || '')
      }
    } else {
      store.rtErr = '当前系统不支持实时心率接口'
    }
    let tick = 0
    store._rtTimer = setInterval(() => {
      tick++
      store.rtLeft = Math.max(0, 30 - tick)
      if (store.rtLeft <= 0) {
        const measured = store.rtVal
        store.stopRealtime(true)
        if (measured) store.recordHr(measured)
        else if (!store.rtErr) store.rtErr = '30 秒内没有读到心率，请贴紧手腕后重试'
        store.emit()
        return
      }
      store.emit()
    }, 1000)
    store.emit()
  },

  stopRealtime(silent) {
    if (store._rtTimer) { clearInterval(store._rtTimer); store._rtTimer = null }
    if (store._rtSubbed && health && typeof health.unsubscribeSample === 'function') {
      try { health.unsubscribeSample({ dataType: DT.HR }) } catch (e) {}
    }
    store._rtSubbed = false
    store.rtOn = false
    store.rtLeft = 0
    if (!silent) store.emit()
  },

  /* ---------- 放松训练 ---------- */
  logRelax(sec, cycles) {
    store._rollDay()
    const day = store.ensureDay(todayKey())
    day.relax = (day.relax || 0) + 1
    day.updated = Date.now()
    const rec = { id: uid(), ts: Date.now(), day: todayKey(), sec: Math.round(sec), cycles: cycles || 0 }
    store.db.relaxLog.push(rec)
    if (store.db.relaxLog.length > 40) store.db.relaxLog.shift()
    store.markDirty(1200)
    store.save()
    store.emit()
  },

  /* ---------- 学习专注护航（手表端原创：专注计时 + 心率联动） ---------- */
  _clearFocusTimer() { if (store._focusTimer) { clearInterval(store._focusTimer); store._focusTimer = null } },

  _ensureFocusTimer() {
    if (!store.db || !store.db.focusActive) { store._clearFocusTimer(); return }
    if (Date.now() >= store.db.focusActive.endAt) { store._finishFocus(store.db.focusActive); return }
    if (store._focusTimer) return
    store._focusTimer = setInterval(() => {
      const a = store.db && store.db.focusActive
      if (!a) { store._clearFocusTimer(); return }
      if (Date.now() >= a.endAt) { store._finishFocus(a); return }
      store.emit()
    }, 1000)
  },

  startFocus(subject, min) {
    if (!store.db) return
    if (store.db.focusActive) return
    const now = Date.now()
    const a = { id: uid(), subject: subject || '其他', min: Math.round(num(min)) || 25, startAt: now, endAt: now + (Math.round(num(min)) || 25) * 60000 }
    store.db.focusActive = a
    store._focusTimer = setInterval(() => {
      const cur = store.db.focusActive
      if (!cur) { store._clearFocusTimer(); return }
      if (Date.now() >= cur.endAt) { store._finishFocus(cur); return }
      store.emit()
    }, 1000)
    store.save()
    store.vib('short')
    store.emit()
  },

  cancelFocus() {
    if (!store.db || !store.db.focusActive) return
    store.db.focusActive = null
    store._clearFocusTimer()
    store.save()
    store.vib('short')
    store.emit()
  },

  /* 提前结束：已专注满 1 分钟则按实际分钟数记入专注记录；不足 1 分钟则放弃本次 */
  finishFocusEarly() {
    const a = store.db && store.db.focusActive
    if (!a) return false
    const now = Date.now()
    const elapsed = now - (a.startAt || now)
    if (elapsed < 60000) { store.cancelFocus(); return false }
    a.min = Math.max(1, Math.round(elapsed / 60000))
    a.endAt = now
    a.early = true
    store._finishFocus(a)
    return true
  },

  _finishFocus(a) {
    if (!store.db || !a) return
    if (store.db.focusActive && store.db.focusActive.id === a.id) store.db.focusActive = null
    store._clearFocusTimer()
    const dayKey = dkey(new Date(a.startAt || Date.now()))
    if (!store.db.days[dayKey]) store.db.days[dayKey] = blankDay(dayKey)
    const day = store.db.days[dayKey]
    const end = a.endAt || Date.now()
    const base = day.resting || day.hrMin || 0
    // 专注时段内的心率采样平均
    let pts = (store.db.hr || []).filter(x => x && x.t >= a.startAt - 60000 && x.t <= end + 60000 && x.v >= 30 && x.v <= 220)
    if (!pts.length && day.hrLast) pts = [{ t: end, v: day.hrLast }]
    let hrAvg = 0
    if (pts.length) hrAvg = Math.round(pts.reduce((s, x) => s + x.v, 0) / pts.length)
    const rec = { id: a.id || uid(), ts: end, day: dayKey, min: a.min, subject: a.subject || '其他', startAt: a.startAt, endAt: end, early: !!a.early, hrAvg, hrBase: base }
    store.db.focusLog.push(rec)
    if (store.db.focusLog.length > 60) store.db.focusLog.splice(0, store.db.focusLog.length - 60)
    day.relax = day.relax || 0
    day.updated = Date.now()
    store.markDirty(1200)
    store.save()
    store.vib('long')
    store.emit()
  },

  focusStats() {
    const tk = todayKey()
    const logs = (store.db && store.db.focusLog) ? store.db.focusLog.slice().sort((a, b) => a.ts - b.ts) : []
    const weekKeys = {}
    for (let i = 0; i < 7; i++) weekKeys[dkey(dayOffset(-i))] = 1
    let todayMin = 0, weekMin = 0, weekCnt = 0, deltaSum = 0, deltaCnt = 0
    logs.forEach(r => {
      if (r.day === tk) todayMin += r.min
      if (weekKeys[r.day]) { weekMin += r.min; weekCnt++ }
      if (r.hrAvg > 0 && r.hrBase > 0) { deltaSum += (r.hrAvg - r.hrBase); deltaCnt++ }
    })
    const avgDelta = deltaCnt ? Math.round(deltaSum / deltaCnt) : null
    const recent = logs.slice(-5).reverse()
    return { todayMin, weekMin, weekCnt, avgDelta, deltaCnt, recent, total: logs.length }
  },

  /* ---------- 设置 ---------- */
  setSetting(k, v) {
    if (!store.db) return
    if (k === 'stepGoal') v = clamp(Math.round(num(v)) || 8000, 2000, 30000)
    if (k === 'relaxSec') v = clamp(Math.round(num(v)) || 120, 60, 300)
    if (k === 'vibe') v = !!v
    store.db.settings[k] = v
    store.save()
    store.emit()
    store.markDirty(600)
  },

  /* ---------- 手机同步（interconnect） ---------- */
  _net() {
    try {
      const c = interconnect.instance()
      store._conn = c
      c.onopen = () => {
        store.connected = true
        store._failCount = 0
        store._clearSend()
        store.syncMsg = '已连接手机'
        store._send({ t: 'vitality/hello', v: 1, device: 'watch', pending: store.dirty ? 1 : 0 })
        store.emit()
        store.scheduleSync(400)
      }
      c.onclose = () => { store.connected = false; store._clearSend(); store.syncMsg = '手机端未连接'; store.emit() }
      c.onerror = () => { store.connected = false; store._clearSend(); store.syncMsg = '同步通道异常'; store.emit() }
      c.onmessage = (msg) => { store._onMessage(msg) }
    } catch (e) {
      console.log('[元气] interconnect unavailable', e)
      store.connected = false
    }
  },

  _send(data, ok, fail) {
    if (!store._conn) { if (fail) fail(); return false }
    let done = false
    const fin = (fn) => { if (done) return; done = true; if (fn) fn() }
    try {
      store._conn.send({
        data,
        success: () => fin(ok),
        fail: (d, code) => { console.log('[元气] send fail', code); fin(fail) }
      })
      return true
    } catch (e) { fin(fail); return false }
  },

  _clearSend() {
    if (store._ackTimer) { clearTimeout(store._ackTimer); store._ackTimer = null }
    store.sending = false
    store.pendingReq = ''
  },

  _clearRetry() { if (store._retryTimer) { clearTimeout(store._retryTimer); store._retryTimer = null } },
  _clearTimers() {
    if (store._flushTimer) { clearTimeout(store._flushTimer); store._flushTimer = null }
    store._clearRetry()
    store._clearSend()
  },

  scheduleSync(ms) {
    if (!store.db) return
    if (store._flushTimer) clearTimeout(store._flushTimer)
    store._flushTimer = setTimeout(() => { store._flushTimer = null; store.flush() }, ms == null ? 1500 : ms)
  },

  _buildOutbox() {
    const msgs = []
    const days = store.lastDays(7).filter(d => d.updated > 0)
    if (!days.find(d => d.day === todayKey())) days.push(store.day())
    // 按 ~700 字符分片，避免超过消息体限制
    let chunk = [], size = 0
    const pushChunk = () => { if (chunk.length) { msgs.push({ t: 'vitality/days', items: chunk }); chunk = []; size = 0 } }
    days.forEach(d => {
      const l = JSON.stringify(d).length
      if (chunk.length && size + l > 700) pushChunk()
      chunk.push(d); size += l
    })
    pushChunk()
    // 今日心率采样点
    const hr = store.db.hrDay === todayKey() ? store.db.hr : []
    for (let i = 0; i < hr.length; i += 60) {
      msgs.push({ t: 'vitality/hr', day: store.db.hrDay, items: hr.slice(i, i + 60) })
    }
    // 放松记录
    const rl = store.db.relaxLog || []
    for (let i = 0; i < rl.length; i += 10) msgs.push({ t: 'vitality/relax', items: rl.slice(i, i + 10) })
    return msgs
  },

  flush() {
    if (!store.connected || !store.db || store.sending) return
    if (!store.outbox.length) {
      if (!store.dirty) return
      store.outbox = store._buildOutbox()
    }
    if (!store.outbox.length) { store.dirty = false; store.db.dirty = false; store.syncedAt = Date.now(); store.save(); store.emit(); return }
    const msg = store.outbox[0]
    const reqId = uid()
    msg.reqId = reqId
    store.sending = true
    store.pendingReq = reqId
    store.syncMsg = '同步中…'
    store.emit()
    store._ackTimer = setTimeout(() => {
      if (store.sending && store.pendingReq === reqId) {
        store._clearSend()
        store.syncMsg = '手机未确认，稍后重试'
        store.emit()
        store._scheduleRetry()
      }
    }, 4000)
    store._send(msg, null, () => {
      if (store.pendingReq === reqId) {
        store._clearSend()
        store.syncMsg = '发送失败，稍后重试'
        store.emit()
        store._scheduleRetry()
      }
    })
  },

  _scheduleRetry() {
    store._clearRetry()
    store._failCount = Math.min(5, store._failCount + 1)
    const wait = Math.min(20000, 2500 * Math.pow(2, Math.max(0, store._failCount - 1)))
    store._retryTimer = setTimeout(() => {
      store._retryTimer = null
      if (store.connected && store.dirty && !store.sending) { store.outbox = []; store.flush() }
    }, wait)
  },

  _scheduleCloudFlush() {
    // 手机分片推送可能连续到达十几条；合并成一次落盘 + 一次重绘，避免手表被写存储/刷新拖卡
    if (store._cloudTimer) clearTimeout(store._cloudTimer)
    store._cloudTimer = setTimeout(() => {
      store._cloudTimer = null
      try { store._rollDay() } catch (e) {}
      store.save()
      store.emit()
    }, 450)
  },

  _onMessage(msg) {
    let d = msg
    let guard = 0
    while (d && typeof d === 'object' && d.data !== undefined && d.data !== null && guard < 3) { d = d.data; guard++ }
    if (typeof d === 'string') { try { d = JSON.parse(d) } catch (e) { return } }
    if (!d || typeof d !== 'object' || !d.t) return

    if (!store.connected) store.connected = true
    store._failCount = 0

    if (d.t === 'vitality/ack') {
      const match = store.sending && (!d.reqId || d.reqId === store.pendingReq)
      if (!match) { store.emit(); return }
      store._clearSend()
      store.outbox.shift()
      if (!store.outbox.length) {
        store.dirty = false
        store.db.dirty = false
        store.syncedAt = Date.now()
        store.syncMsg = '已同步到手机'
        store.save()
        store.emit()
      } else {
        store._clearRetry()
        setTimeout(() => { if (store.connected && !store.sending) store.flush() }, 120)
      }
      store.emit()
      return
    }
    if (d.t === 'vitality/config' && d.cfg && typeof d.cfg === 'object') {
      const c = d.cfg
      if (c.stepGoal != null) store.db.settings.stepGoal = clamp(Math.round(num(c.stepGoal)) || 8000, 2000, 30000)
      if (c.relaxSec != null) store.db.settings.relaxSec = clamp(Math.round(num(c.relaxSec)) || 120, 60, 300)
      if (c.vibe != null) store.db.settings.vibe = !!c.vibe
      store.save(); store.emit()
      return
    }
    if (d.t === 'vitality/pull') {
      store.outbox = []
      store.dirty = true
      store.scheduleSync(200)
      return
    }
    if (d.t === 'vitality/cloud' && Array.isArray(d.items)) {
      // 手机端从「小米运动健康」云端读到的真实数据：按非零字段合并，保留手表本地的放松/专注记录
      let touched = false
      d.items.forEach(it => {
        if (!it || !/^\d{4}-\d{2}-\d{2}$/.test(it.day || '')) return
        const cur = store.db.days[it.day] || blankDay(it.day)
        const b = blankDay(it.day)
        Object.keys(b).forEach(f => { if (f !== 'sleep' && typeof cur[f] === 'number') b[f] = cur[f] })
        if (cur.sleep) b.sleep = cur.sleep
        Object.keys(b).forEach(f => {
          if (f === 'sleep') return
          if (typeof it[f] === 'number' && it[f] > 0) b[f] = (f === 'steps' || f === 'kcal' || f === 'relax') ? Math.max(num(cur[f]), it[f]) : it[f]
        })
        b.relax = Math.max(num(cur.relax), num(it.relax))
        if (it.sleep && it.sleep.dur > 0) {
          const sl = it.sleep
          b.sleep = { dur: num(sl.dur), deep: num(sl.deep), light: num(sl.light), rem: num(sl.rem), awake: num(sl.awake), start: num(sl.start), end: num(sl.end) }
          b.sleep.score = sl.score != null ? num(sl.score) : sleepScore(b.sleep)
        } else if (cur.sleep) b.sleep = cur.sleep
        b.updated = Math.max(num(cur.updated), num(it.updated), 1)
        store.db.days[it.day] = b
        touched = true
      })
      if (touched) {
        store.syncMsg = '已接收手机云端数据'
        store._scheduleCloudFlush()
      }
      return
    }
    if (d.t === 'vitality/hr' && d.day && Array.isArray(d.items)) {
      if (store.db.hrDay !== d.day) { store.db.hrDay = d.day; store.db.hr = [] }
      const seen = {}
      store.db.hr.forEach(x => { seen[x.t] = 1 })
      d.items.forEach(x => { if (x && x.t > 0 && x.v > 0 && !seen[x.t]) { store.db.hr.push({ t: x.t, v: Math.round(x.v) }); seen[x.t] = 1 } })
      store.db.hr.sort((a, b) => a.t - b.t)
      store.db.hr = store.db.hr.slice(-MAX_HR)
      store.syncMsg = '已接收手机心率数据'
      store._scheduleCloudFlush()
      return
    }
    if (d.t === 'vitality/ping') {
      store._send({ t: 'vitality/pong', v: 1 })
      return
    }
  },

  syncNow() {
    if (!store.connected) { store.syncMsg = '手机端未连接，打开手机 App 后会自动同步'; store.emit(); return }
    store.outbox = []
    store.dirty = true
    store._clearSend()
    store.flush()
  }
}

export default store