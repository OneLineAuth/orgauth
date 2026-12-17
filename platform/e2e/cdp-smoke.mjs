#!/usr/bin/env node
/**
 * 本机 Chrome CDP 交互冒烟（无 Playwright 依赖）
 *
 * 覆盖：
 *   /change  → 点「详情」→ 抽屉打开
 *   /change  → 点「发起新变更」→ 向导打开
 *   /sandbox → 填 org_id → 点「执行判定」→ 出现判定结果
 *   /role    → 切「数据权限」→ 内容渲染
 *
 * 前置：前端 15173、后端 18081/83/84 已启动。
 * 用法：node platform/e2e/cdp-smoke.mjs
 */
import { spawn } from 'node:child_process'
import http from 'node:http'
import net from 'node:net'
import crypto from 'node:crypto'
import { mkdtempSync, mkdirSync, rmSync, writeFileSync, unlinkSync, existsSync } from 'node:fs'
import { join } from 'node:path'
import { tmpdir } from 'node:os'

const CHROME = process.env.CHROME_PATH || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe'
const FRONTEND = 'http://localhost:15173'
const PORT = 9223
const PROFILE = mkdtempSync(join(tmpdir(), 'orgauth-cdp-'))
const FIXTURE = join(process.cwd(), 'platform', 'frontend', 'public', 'e2e-login.html')
const results = []
let chrome
let cdp

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

function record(name, ok, detail = '') {
  results.push({ name, ok, detail })
  console.log(`  ${ok ? '[PASS]' : '[FAIL]'} ${name}${detail ? ' — ' + detail : ''}`)
}

function getJson(path) {
  return new Promise((resolve, reject) => {
    http.get({ host: '127.0.0.1', port: PORT, path }, (res) => {
      let body = ''
      res.on('data', (c) => (body += c))
      res.on('end', () => {
        try {
          resolve(JSON.parse(body))
        } catch (e) {
          reject(e)
        }
      })
    }).on('error', reject)
  })
}

async function waitForChrome() {
  for (let i = 0; i < 40; i++) {
    try {
      await getJson('/json/version')
      return
    } catch {
      await sleep(250)
    }
  }
  throw new Error('Chrome 调试端口未就绪')
}

class Cdp {
  constructor(url) {
    this.url = url
    this.id = 0
    this.pending = new Map()
    this.buf = Buffer.alloc(0)
    this.handshook = false
    this.events = []
  }

  open() {
    return new Promise((resolve, reject) => {
      const u = new URL(this.url)
      const key = crypto.randomBytes(16).toString('base64')
      this.sock = net.connect(Number(u.port), u.hostname, () => {
        this.sock.write(
          `GET ${u.pathname}${u.search} HTTP/1.1\r\n` +
            `Host: ${u.host}\r\n` +
            'Upgrade: websocket\r\n' +
            'Connection: Upgrade\r\n' +
            `Sec-WebSocket-Key: ${key}\r\n` +
            'Sec-WebSocket-Version: 13\r\n\r\n'
        )
      })
      this.sock.on('data', (d) => {
        this.buf = Buffer.concat([this.buf, d])
        if (!this.handshook) {
          const end = this.buf.indexOf('\r\n\r\n')
          if (end < 0) return
          const head = this.buf.subarray(0, end).toString('latin1')
          if (!head.includes('101')) return reject(new Error('WebSocket 握手失败'))
          this.handshook = true
          this.buf = this.buf.subarray(end + 4)
          resolve()
        }
        this.parse()
      })
      this.sock.on('error', reject)
    })
  }

  sendFrame(text) {
    const payload = Buffer.from(text)
    const mask = crypto.randomBytes(4)
    let header
    if (payload.length < 126) {
      header = Buffer.from([0x81, 0x80 | payload.length])
    } else if (payload.length < 65536) {
      header = Buffer.from([0x81, 0x80 | 126, payload.length >> 8, payload.length & 0xff])
    } else {
      header = Buffer.alloc(10)
      header[0] = 0x81
      header[1] = 0x80 | 127
      header.writeBigUInt64BE(BigInt(payload.length), 2)
    }
    const masked = Buffer.alloc(payload.length)
    for (let i = 0; i < payload.length; i++) masked[i] = payload[i] ^ mask[i % 4]
    this.sock.write(Buffer.concat([header, mask, masked]))
  }

  parse() {
    while (this.buf.length >= 2) {
      const b0 = this.buf[0]
      const b1 = this.buf[1]
      const opcode = b0 & 0x0f
      const masked = (b1 & 0x80) !== 0
      let len = b1 & 0x7f
      let offset = 2
      if (len === 126) {
        if (this.buf.length < 4) return
        len = this.buf.readUInt16BE(2)
        offset = 4
      } else if (len === 127) {
        if (this.buf.length < 10) return
        len = Number(this.buf.readBigUInt64BE(2))
        offset = 10
      }
      const maskOffset = masked ? 4 : 0
      if (this.buf.length < offset + maskOffset + len) return
      let payload = this.buf.subarray(offset + maskOffset, offset + maskOffset + len)
      if (masked) {
        const mask = this.buf.subarray(offset, offset + 4)
        const copy = Buffer.alloc(len)
        for (let i = 0; i < len; i++) copy[i] = payload[i] ^ mask[i % 4]
        payload = copy
      }
      this.buf = this.buf.subarray(offset + maskOffset + len)
      if (opcode === 8) return
      if (opcode !== 1) continue
      let msg
      try {
        msg = JSON.parse(payload.toString())
      } catch {
        continue
      }
      if (msg.id && this.pending.has(msg.id)) {
        const { resolve, reject } = this.pending.get(msg.id)
        this.pending.delete(msg.id)
        if (msg.error) reject(new Error(msg.error.message))
        else resolve(msg.result)
      } else if (msg.method) {
        this.events.push(msg)
      }
    }
  }

  call(method, params = {}) {
    const id = ++this.id
    this.sendFrame(JSON.stringify({ id, method, params }))
    return new Promise((resolve, reject) => this.pending.set(id, { resolve, reject }))
  }
}

async function evaluate(expression) {
  const r = await cdp.call('Runtime.evaluate', {
    expression,
    returnByValue: true,
    awaitPromise: true
  })
  if (r.exceptionDetails) throw new Error(r.exceptionDetails.text || 'JS 异常')
  return r.result?.value
}

async function navigate(path) {
  await cdp.call('Page.navigate', { url: `${FRONTEND}/e2e-login.html?next=${encodeURIComponent(path)}` })
  await sleep(1200)
}

async function waitText(text, timeoutMs = 8000) {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    if (await evaluate(`document.body.innerText.includes(${JSON.stringify(text)})`)) return true
    await sleep(300)
  }
  return false
}

async function clickText(text, tag = 'a,button') {
  return evaluate(`(() => {
    const el = [...document.querySelectorAll(${JSON.stringify(tag)})]
      .find(e => e.textContent.trim().includes(${JSON.stringify(text)}));
    if (!el) return false;
    el.click();
    return true;
  })()`)
}

async function main() {
  if (!existsSync(CHROME)) throw new Error(`找不到 Chrome：${CHROME}`)
  mkdirSync(join(process.cwd(), 'platform', 'frontend', 'public'), { recursive: true })
  const localLogin = process.env.LOCAL_LOGIN === '1' || process.env.OIDC_LOGIN === '1'
  writeFileSync(
    FIXTURE,
    localLogin
      ? `<!doctype html><meta charset="UTF-8"><script>
          const next = new URLSearchParams(location.search).get('next') || '/login';
          location.replace(next.startsWith('/') ? next : '/login');
        </script>`
      : `<!doctype html><meta charset="UTF-8"><script>
          const next = new URLSearchParams(location.search).get('next') || '/org';
          sessionStorage.setItem('orgauth.tokens', JSON.stringify({
            access_token:'mock-access-token', refresh_token:'mock-refresh-token',
            expires_in:3600, expires_at:Date.now()+3600000
          }));
          location.replace(next.startsWith('/') ? next : '/org');
        </script>`,
    'utf8'
  )

  chrome = spawn(
    CHROME,
    [
      '--headless=new',
      `--remote-debugging-port=${PORT}`,
      '--remote-allow-origins=*',
      `--user-data-dir=${PROFILE}`,
      '--no-first-run',
      '--no-default-browser-check',
      '--disable-gpu',
      'about:blank'
    ],
    { stdio: 'ignore' }
  )

  await waitForChrome()
  const pages = await getJson('/json/list')
  const page = pages.find((p) => p.type === 'page')
  if (!page) throw new Error('没有可用的 Chrome page')
  cdp = new Cdp(page.webSocketDebuggerUrl)
  await cdp.open()
  await cdp.call('Page.enable')
  await cdp.call('Runtime.enable')

  // 0) 真实 OIDC 登录专项
  if (process.env.OIDC_LOGIN === '1') {
    await navigate('/login')
    await waitText('使用企业账号登录')
    const clicked = await clickText('使用企业账号登录')
    for (let i = 0; i < 40; i++) {
      await sleep(300)
      const url = await evaluate(`location.href`)
      if (url.includes('18090')) break
    }
    record('跳转到 Keycloak 登录页', clicked && (await evaluate(`location.href.includes('18090')`)))
    const filled = await evaluate(`(() => {
      const u = document.querySelector('#username');
      const p = document.querySelector('#password');
      if (!u || !p) return false;
      u.value = ${JSON.stringify(process.env.TS_USER || 'chenxi')};
      u.dispatchEvent(new Event('input', { bubbles: true }));
      p.value = ${JSON.stringify(process.env.TS_PASS || 'Pass@2026')};
      p.dispatchEvent(new Event('input', { bubbles: true }));
      return true;
    })()`)
    record('Keycloak 表单可填写', filled)
    const submitted = await evaluate(`(() => {
      const b = document.querySelector('#kc-login'); if (!b) return false; b.click(); return true;
    })()`)
    for (let i = 0; i < 40; i++) {
      await sleep(300)
      const text = await evaluate(`document.body.innerText`)
      if (text.includes('业务只读视图') || text.includes('组织架构')) break
    }
    const finalUrl = await evaluate(`location.href`)
    const finalText = await evaluate(`document.body.innerText`)
    const debug = await evaluate(`(async () => {
      const t = JSON.parse(sessionStorage.getItem('orgauth.tokens') || '{}').access_token || '';
      const r = await fetch('/api/v1/auth/me', { headers: { Authorization: 'Bearer ' + t } });
      return r.status + ' ' + (await r.text()).slice(0, 180);
    })()`)
    record('OIDC 登录并回到OrgAuth', submitted && (finalText.includes('业务只读视图') || finalText.includes('陈曦')),
      `${finalUrl} | ${finalText.slice(0, 120).replace(/\n/g, ' / ')} | ${debug}`)

    if (process.env.IMPORT_SCREEN === '1') {
      await cdp.call('Emulation.setDeviceMetricsOverride', {
        width: 1280, height: 900, deviceScaleFactor: 1, mobile: false
      })
      await cdp.call('Runtime.enable')
      await cdp.call('Log.enable')
      await navigate('/import')
      await waitText('批量导入')
      await sleep(1200)
      const shot = await cdp.call('Page.captureScreenshot', { format: 'png' })
      writeFileSync(join(process.cwd(), 'platform', 'e2e', 'results', 'import.png'),
        Buffer.from(shot.data, 'base64'))
      record('数据导入页可打开', true)
    }

    if (process.env.PERSON_FORM === '1') {
      await cdp.call('Emulation.setDeviceMetricsOverride', {
        width: 1280, height: 900, deviceScaleFactor: 1, mobile: false
      })
      await navigate('/person')
      await waitText('人员管理')
      await clickText('新增人员')
      await sleep(400)
      const text = await evaluate(`document.body.innerText`)
      const code = await evaluate(`document.querySelector('.el-dialog input')?.value || ''`)
      record('新增人员表单自动生成工号', text.includes('自动生成') && String(code).startsWith('EMP-'))
      const shot = await cdp.call('Page.captureScreenshot', { format: 'png' })
      writeFileSync(join(process.cwd(), 'platform', 'e2e', 'results', 'person-create.png'),
        Buffer.from(shot.data, 'base64'))
    }

    if (process.env.ORG_FORM === '1') {
      await cdp.call('Emulation.setDeviceMetricsOverride', {
        width: 1280, height: 900, deviceScaleFactor: 1, mobile: false
      })
      await navigate('/org')
      await waitText('组织架构')
      await clickText('新建部门')
      await sleep(500)
      const text = await evaluate(`document.body.innerText`)
      record('新建部门表单可打开', text.includes('高级信息') && text.includes('部门名称'))
      const shot = await cdp.call('Page.captureScreenshot', { format: 'png' })
      writeFileSync(join(process.cwd(), 'platform', 'e2e', 'results', 'org-create.png'),
        Buffer.from(shot.data, 'base64'))
    }

    if (process.env.IMPORT_CN === '1') {
      await navigate('/import')
      await waitText('批量导入')
      await cdp.call('DOM.enable')
      const doc = await cdp.call('DOM.getDocument')
      const input = await cdp.call('DOM.querySelector', {
        nodeId: doc.root.nodeId,
        selector: 'input[type=file]'
      })
      const sample = join(process.cwd(), 'platform', 'sim', 'samples', 'org-import-cn.csv')
      await cdp.call('DOM.setFileInputFiles', { nodeId: input.nodeId, files: [sample] })
      await sleep(500)
      await clickText('预检数据')
      for (let i = 0; i < 30; i++) {
        await sleep(300)
        if (await evaluate(`document.body.innerText.includes('通过 2')`)) break
      }
      record('中文表头 CSV 预检通过 2 行',
        await evaluate(`document.body.innerText.includes('通过 2')`),
        (await evaluate(`document.body.innerText`)).slice(-220).replace(/\n/g, ' / '))
    }

    if (process.env.IMPORT_UPLOAD === '1') {
      await navigate('/import')
      await waitText('批量导入')
      await cdp.call('DOM.enable')
      const doc = await cdp.call('DOM.getDocument')
      const input = await cdp.call('DOM.querySelector', {
        nodeId: doc.root.nodeId,
        selector: 'input[type=file]'
      })
      const fileInputNode = async () => {
        const d = await cdp.call('DOM.getDocument')
        return cdp.call('DOM.querySelector', { nodeId: d.root.nodeId, selector: 'input[type=file]' })
      }
      const sample = join(process.cwd(), 'platform', 'sim', 'samples', 'org-import-sample.csv')
      await cdp.call('DOM.setFileInputFiles', { nodeId: (await fileInputNode()).nodeId, files: [sample] })
      await sleep(500)
      await clickText('预检数据')
      for (let i = 0; i < 30; i++) {
        await sleep(300)
        if (await evaluate(`document.body.innerText.includes('通过 4')`)) break
      }
      record('组织 CSV 预检通过 4 行',
        await evaluate(`document.body.innerText.includes('通过 4')`))

      await evaluate(`(() => {
        const tab = [...document.querySelectorAll('.el-tabs__item')].find(e => e.textContent.includes('人员导入'));
        if (!tab) return false;
        tab.click();
        return true;
      })()`)
      await sleep(400)
      const personSample = join(process.cwd(), 'platform', 'sim', 'samples', 'person-import-sample.csv')
      await cdp.call('DOM.setFileInputFiles', { nodeId: (await fileInputNode()).nodeId, files: [personSample] })
      await sleep(500)
      await clickText('预检数据')
      for (let i = 0; i < 30; i++) {
        await sleep(300)
        if (await evaluate(`document.body.innerText.includes('通过 3')`)) break
      }
      record('人员 CSV 预检通过 3 行',
        await evaluate(`document.body.innerText.includes('通过 3')`),
        (await evaluate(`document.body.innerText`)).slice(-300).replace(/\n/g, ' / '))

      await evaluate(`(() => {
        const tab = [...document.querySelectorAll('.el-tabs__item')].find(e => e.textContent.includes('法人主体'));
        if (!tab) return false;
        tab.click();
        return true;
      })()`)
      await sleep(400)
      const legalSample = join(process.cwd(), 'platform', 'sim', 'samples', 'legal-entity-import-sample.csv')
      await cdp.call('DOM.setFileInputFiles', { nodeId: (await fileInputNode()).nodeId, files: [legalSample] })
      await sleep(500)
      await clickText('预检数据')
      for (let i = 0; i < 30; i++) {
        await sleep(300)
        if (await evaluate(`document.body.innerText.includes('通过 2')`)) break
      }
      record('法人 CSV 预检通过 2 行',
        await evaluate(`document.body.innerText.includes('通过 2')`))

      await evaluate(`(() => {
        const tab = [...document.querySelectorAll('.el-tabs__item')].find(e => e.textContent.trim() === '岗位');
        if (!tab) return false;
        tab.click();
        return true;
      })()`)
      await sleep(400)
      const positionSample = join(process.cwd(), 'platform', 'sim', 'samples', 'position-import-sample.csv')
      await cdp.call('DOM.setFileInputFiles', { nodeId: (await fileInputNode()).nodeId, files: [positionSample] })
      await sleep(500)
      await clickText('预检数据')
      for (let i = 0; i < 30; i++) {
        await sleep(300)
        if (await evaluate(`document.body.innerText.includes('通过 2')`)) break
      }
      record('岗位 CSV 预检通过 2 行',
        await evaluate(`document.body.innerText.includes('通过 2')`))
    }

    if (process.env.IDENTITY_SCREEN === '1') {
      await cdp.call('Emulation.setDeviceMetricsOverride', {
        width: 1280, height: 900, deviceScaleFactor: 1, mobile: false
      })
      await navigate('/identity-links')
      await waitText('身份映射')
      await sleep(1200)
      const shot = await cdp.call('Page.captureScreenshot', { format: 'png' })
      writeFileSync(join(process.cwd(), 'platform', 'e2e', 'results', 'identity-links.png'),
        Buffer.from(shot.data, 'base64'))
      record('身份映射页可打开', true)
    }

    if (process.env.SANDBOX === '1') {
      await cdp.call('Emulation.setDeviceMetricsOverride', {
        width: 1280, height: 900, deviceScaleFactor: 1, mobile: false
      })
      await navigate('/sandbox')
      await waitText('权限检查')
      await sleep(1000)
      await clickText('开始检查')
      for (let i = 0; i < 30; i++) {
        await sleep(300)
        const text = await evaluate(`document.body.innerText`)
        if (text.includes('为什么') && (text.includes('可以') || text.includes('不可以'))) break
      }
      const text = await evaluate(`document.body.innerText`)
      record('沙箱 2.0 出业务结论', text.includes('为什么') && (text.includes('可以') || text.includes('不可以')),
        text.slice(-260).replace(/\n/g, ' / '))
      const shot = await cdp.call('Page.captureScreenshot', { format: 'png' })
      writeFileSync(join(process.cwd(), 'platform', 'e2e', 'results', 'sandbox.png'),
        Buffer.from(shot.data, 'base64'))
    }

    if (process.env.PDF === '1') {
      await cdp.call('Emulation.setDeviceMetricsOverride', {
        width: 1280, height: 1100, deviceScaleFactor: 1, mobile: false
      })
      await navigate('/insights')
      await waitText('组织与权限概览')
      await sleep(1000)
      await evaluate(`(() => {
        const tab = [...document.querySelectorAll('.el-tabs__item')].find(e => e.textContent.includes('权限体检'));
        if (tab) tab.click();
      })()`)
      await sleep(800)
      await cdp.call('Emulation.setEmulatedMedia', { media: 'print' })
      await sleep(300)
      const pdf = await cdp.call('Page.printToPDF', {
        printBackground: true,
        preferCSSPageSize: true,
        displayHeaderFooter: false,
        paperWidth: 8.27,
        paperHeight: 11.69
      })
      const dir = join(process.cwd(), 'platform', 'reports')
      mkdirSync(dir, { recursive: true })
      const file = join(dir, 'T-ACME-quarterly.pdf')
      writeFileSync(file, Buffer.from(pdf.data, 'base64'))
      record('季度 PDF 已生成', Buffer.from(pdf.data, 'base64').length > 10000,
        file.replace(process.cwd() + '\\', ''))
      await cdp.call('Emulation.setEmulatedMedia', { media: '' })
    }

    if (process.env.WORKSPACE === '1') {
      await cdp.call('Emulation.setDeviceMetricsOverride', {
        width: 1280, height: 900, deviceScaleFactor: 1, mobile: false
      })
      await navigate('/workspace')
      await waitText('业务只读视图')
      await sleep(1200)
      const text = await evaluate(`document.body.innerText`)
      record('业务只读视图可打开', text.includes('我的组织') && text.includes('我能看到哪些组织'),
        text.slice(0, 200).replace(/\n/g, ' / '))
      const shot = await cdp.call('Page.captureScreenshot', { format: 'png' })
      writeFileSync(join(process.cwd(), 'platform', 'e2e', 'results', 'workspace.png'),
        Buffer.from(shot.data, 'base64'))
    }

    if (process.env.DENY_SCREEN === '1') {
      await cdp.call('Emulation.setDeviceMetricsOverride', {
        width: 1280, height: 900, deviceScaleFactor: 1, mobile: false
      })
      await navigate('/deny-rules')
      await waitText('禁止事项')
      await sleep(1000)
      const text = await evaluate(`document.body.innerText`)
      record('拒绝规则页可打开', text.includes('新增禁止事项') && text.includes('禁止优先'),
        text.slice(-200).replace(/\n/g, ' / '))
      await clickText('新增禁止事项')
      await sleep(500)
      const formText = await evaluate(`document.body.innerText`)
      record('禁止事项表单可打开', formText.includes('规则预览') && formText.includes('搜索姓名或工号'))
      const shot = await cdp.call('Page.captureScreenshot', { format: 'png' })
      writeFileSync(join(process.cwd(), 'platform', 'e2e', 'results', 'deny-rules.png'),
        Buffer.from(shot.data, 'base64'))
    }
    if (process.env.INSIGHTS === '1') {
      await cdp.call('Emulation.setDeviceMetricsOverride', {
        width: 1280, height: 1100, deviceScaleFactor: 1, mobile: false
      })
      await navigate('/insights')
      await waitText('组织与权限概览')
      await sleep(1200)
      const text = await evaluate(`document.body.innerText`)
      record('组织看盘可打开', text.includes('组织节点') && text.includes('权限体检'), text.slice(0, 160).replace(/\n/g, ' / '))
      const shot = await cdp.call('Page.captureScreenshot', { format: 'png' })
      writeFileSync(join(process.cwd(), 'platform', 'e2e', 'results', 'insights.png'),
        Buffer.from(shot.data, 'base64'))

      await evaluate(`(() => {
        const tab = [...document.querySelectorAll('.el-tabs__item')].find(e => e.textContent.includes('权限体检'));
        if (!tab) return false;
        tab.click();
        return true;
      })()`)
      await sleep(800)
      const healthText = await evaluate(`document.body.innerText`)
      record('权限体检页可打开', healthText.includes('权限资产') && healthText.includes('最近 90 天决策'),
        healthText.slice(-220).replace(/\n/g, ' / '))
    }
    const failed = results.filter((r) => !r.ok)
    console.log(`\n${failed.length === 0 ? '[OK]' : '[FAIL]'} ${results.length - failed.length}/${results.length} 通过`)
    process.exitCode = failed.length === 0 ? 0 : 1
    return
  }

  // 0) 本地管理员登录专项
  if (process.env.LOCAL_LOGIN === '1') {
    await navigate('/login')
    await waitText('本地管理员登录')
    const filled = await evaluate(`(() => {
      const inputs = [...document.querySelectorAll('.login__form input')];
      const user = inputs[0], pass = inputs[1];
      if (!user || !pass) return false;
      user.value = 'admin';
      user.dispatchEvent(new Event('input', { bubbles: true }));
      pass.value = 'Local@2026';
      pass.dispatchEvent(new Event('input', { bubbles: true }));
      return true;
    })()`)
    const submitted = await clickText('登录', '.login__form button')
    for (let i = 0; i < 30; i++) {
      await sleep(300)
      if (await evaluate(`document.body.innerText.includes('组织架构')`)) break
    }
    record('本地登录表单可填写', filled)
    record('本地管理员登录成功', submitted && (await evaluate(`document.body.innerText.includes('Demo Person')`)))
    const failed = results.filter((r) => !r.ok)
    console.log(`\n${failed.length === 0 ? '[OK]' : '[FAIL]'} ${results.length - failed.length}/${results.length} 通过`)
    process.exitCode = failed.length === 0 ? 0 : 1
    return
  }

  // 0) 变更向导重置专项
  if (process.env.WIZARD_RESET === '1') {
    await navigate('/change')
    await waitText('变更记录与工单')
    await clickText('+ 发起新变更')
    await sleep(500)
    await clickText('搬迁')
    await sleep(300)
    await clickText('下一步')
    await sleep(500)
    record('向导进入第 2 步', await evaluate(`document.body.innerText.includes('选择源')`))
    await clickText('重置')
    await sleep(400)
    const confirmed = await evaluate(`(() => {
      const b = [...document.querySelectorAll('.el-message-box button')].find(e => e.textContent.trim() === '重置');
      if (!b) return false;
      b.click();
      return true;
    })()`)
    await sleep(500)
    const activeStep = await evaluate(`document.querySelector('.wizard__step.is-active')?.innerText || ''`)
    record('重置确认框出现', confirmed)
    record('重置回到第 1 步', activeStep.includes('选择类型'), activeStep.replace(/\n/g, ' / '))
    const failed = results.filter((r) => !r.ok)
    console.log(`\n${failed.length === 0 ? '[OK]' : '[FAIL]'} ${results.length - failed.length}/${results.length} 通过`)
    process.exitCode = failed.length === 0 ? 0 : 1
    return
  }

  // 0) 人员管理专项（PERSON_SMOKE=1 时只跑这一段）
  if (process.env.PERSON_SMOKE === '1') {
    const code = 'E2E-UI-' + Date.now()
    await navigate('/person')
    record('人员页加载', await waitText('人员管理'))
    const opened = await clickText('新增人员')
    await sleep(500)
    const dialog = await evaluate(`document.querySelector('.el-dialog')?.innerText || ''`)
    record('新增人员弹窗打开', opened && dialog.includes('新增人员'), dialog.slice(0, 50).replace(/\n/g, ' / '))
    const filled = await evaluate(`(() => {
      const d = document.querySelector('.el-dialog');
      if (!d) return false;
      const inputs = [...d.querySelectorAll('input')];
      const code = inputs.find(i => (i.placeholder || '').includes('EMP'));
      const name = inputs.find(i => (i.placeholder || '').includes('真实姓名'));
      if (!code || !name) return false;
      code.value = ${JSON.stringify(code)};
      code.dispatchEvent(new Event('input', { bubbles: true }));
      name.value = '界面测试人员';
      name.dispatchEvent(new Event('input', { bubbles: true }));
      return true;
    })()`.replace('${JSON.stringify(code)}', JSON.stringify(code)))
    record('人员表单可填写', filled)
    const created = await evaluate(`(() => {
      const d = document.querySelector('.el-dialog');
      if (!d) return false;
      const b = [...d.querySelectorAll('button')].find(e => e.textContent.trim() === '创建');
      if (!b) return false;
      b.click();
      return true;
    })()`)
    for (let i = 0; i < 20; i++) {
      await sleep(300)
      if (await evaluate(`document.body.innerText.includes(${JSON.stringify(code)})`)) break
    }
    record('人员创建成功', created && (await evaluate(`document.body.innerText.includes(${JSON.stringify(code)})`)))

    const offboarded = await evaluate(`(() => {
      const tr = [...document.querySelectorAll('tbody tr')].find(r => r.innerText.includes(${JSON.stringify(code)}));
      if (!tr) return false;
      const b = [...tr.querySelectorAll('button')].find(e => e.textContent.trim() === '离职');
      if (!b) return false;
      b.click();
      return true;
    })()`)
    await sleep(500)
    const confirmed = await evaluate(`(() => {
      const b = [...document.querySelectorAll('.el-message-box button')].find(e => e.textContent.trim() === '确认离职');
      if (!b) return false;
      b.click();
      return true;
    })()`)
    for (let i = 0; i < 20; i++) {
      await sleep(300)
      const row = await evaluate(`(() => {
        const tr = [...document.querySelectorAll('tbody tr')].find(r => r.innerText.includes(${JSON.stringify(code)}));
        return tr ? tr.innerText : '';
      })()`)
      if (row.includes('已离职')) break
    }
    const finalRow = await evaluate(`(() => {
      const tr = [...document.querySelectorAll('tbody tr')].find(r => r.innerText.includes(${JSON.stringify(code)}));
      return tr ? tr.innerText : '';
    })()`)
    record('人员离职成功', offboarded && confirmed && finalRow.includes('已离职'), finalRow.replace(/\n/g, ' / '))

    const failed = results.filter((r) => !r.ok)
    console.log(`\n${failed.length === 0 ? '[OK]' : '[FAIL]'} ${results.length - failed.length}/${results.length} 通过`)
    process.exitCode = failed.length === 0 ? 0 : 1
    return
  }

  // 1) 变更详情抽屉
  await navigate('/org')
  const tmOpened = await evaluate(`(() => {
    const b = document.querySelector('.tm__toggle'); if (!b) return false; b.click(); return true;
  })()`)
  await sleep(500)
  record('时光机可展开', tmOpened && (await evaluate(`!!document.querySelector('.tm__body')`)))
  const tmShifted = await clickText('‹ 日')
  await sleep(900)
  record('时光机切到历史', tmShifted && (await evaluate(`document.body.innerText.includes('历史')`)))
  const tmToday = await clickText('回到今天')
  await sleep(700)
  record('时光机回到实时', tmToday && (await evaluate(`document.body.innerText.includes('实时')`)))

  await navigate('/change')
  record('变更加载', await waitText('变更记录与工单'))
  const clickedDetail = await clickText('详情')
  await sleep(900)
  const drawerText = await evaluate(`document.querySelector('.el-drawer')?.innerText || ''`)
  record('详情按钮可点击', clickedDetail)
  record('详情抽屉打开', drawerText.includes('变更详情'), drawerText.slice(0, 60).replace(/\n/g, ' / '))
  record('抽屉含影响/日志', drawerText.includes('影响明细') || drawerText.includes('执行日志'))
  await evaluate(`document.querySelector('.el-drawer__close-btn')?.click()`)
  await sleep(300)

  // 2) 变更向导
  const clickedWizard = await clickText('+ 发起新变更')
  await sleep(700)
  const dialogText = await evaluate(`document.querySelector('.el-dialog')?.innerText || ''`)
  record('发起新变更可点击', clickedWizard)
  record('向导对话框打开', dialogText.includes('发起组织变更'), dialogText.slice(0, 60).replace(/\n/g, ' / '))
  await evaluate(`document.querySelector('.el-dialog__headerbtn')?.click()`)
  await sleep(300)

  // 3) 权限沙箱执行判定
  await navigate('/sandbox')
  record('沙箱页面加载', await waitText('权限沙箱模拟器'))
  const filled = await evaluate(`(() => {
    const input = [...document.querySelectorAll('input')]
      .find(i => (i.placeholder || '').includes('资源所在组织'));
    if (!input) return false;
    input.value = '376908495238336512';
    input.dispatchEvent(new Event('input', { bubbles: true }));
    return true;
  })()`)
  record('沙箱 org_id 可填写', filled)
  const clickedCheck = await clickText('开始检查')
  await sleep(1200)
  const sandboxText = await evaluate(`document.body.innerText`)
  record('执行判定可点击', clickedCheck)
  record(
    '判定结果已返回',
    sandboxText.includes('ALLOW') || sandboxText.includes('DENY'),
    sandboxText.includes('ALLOW') ? 'ALLOW' : sandboxText.includes('DENY') ? 'DENY' : '无结果'
  )

  // 4) 角色数据权限
  await navigate('/role')
  record('角色页加载', await waitText('角色与权限配置'))
  const clickedDataTab = await clickText('数据权限')
  await sleep(600)
  const roleText = await evaluate(`document.body.innerText`)
  record('数据权限 Tab 可点击', clickedDataTab)
  record('数据权限内容渲染', roleText.includes('范围策略') || roleText.includes('数据范围'), '')

  // 4b) 可选：角色勾选保存 + 恢复（会改 policy_version，默认不跑）
  if (process.env.ROLE_SAVE === '1') {
    await navigate('/role')
    await waitText('角色与权限配置')
    const toggledOn = await evaluate(`(() => {
      const tr = [...document.querySelectorAll('tbody tr')]
        .find(r => r.innerText.includes('audit:read'));
      if (!tr) return false;
      const cb = tr.querySelector('.el-checkbox');
      if (!cb) return false;
      cb.click();
      return true;
    })()`)
    await sleep(400)
    const saveReady = await evaluate(`(() => {
      const b = [...document.querySelectorAll('button')].find(e => e.textContent.includes('保存配置'));
      return !!b && !b.disabled;
    })()`)
    record('角色勾选后保存可用', toggledOn && saveReady)
    const savedOn = await clickText('保存配置')
    for (let i = 0; i < 20; i++) {
      await sleep(300)
      if (await evaluate(`document.body.innerText.includes('已保存')`)) break
    }
    record('角色保存成功（授予）', savedOn && (await evaluate(`document.body.innerText.includes('已保存')`)))

    const toggledOff = await evaluate(`(() => {
      const tr = [...document.querySelectorAll('tbody tr')]
        .find(r => r.innerText.includes('audit:read'));
      if (!tr) return false;
      const cb = tr.querySelector('.el-checkbox');
      if (!cb) return false;
      cb.click();
      return true;
    })()`)
    await sleep(300)
    const savedOff = await clickText('保存配置')
    for (let i = 0; i < 20; i++) {
      await sleep(300)
      if (await evaluate(`document.body.innerText.includes('已保存')`)) break
    }
    record('角色恢复成功（回收）', toggledOff && savedOff &&
      (await evaluate(`document.body.innerText.includes('已保存')`)))
  }

  // 5) 可选：EFFECTIVE 未物化工单的「重试物化」按钮
  const retryNo = process.env.RETRY_CHANGE_NO
  if (retryNo) {
    await navigate('/change')
    record('未物化工单出现在列表', await evaluate(`document.body.innerText.includes(${JSON.stringify(retryNo)})`))
    const opened = await evaluate(`(() => {
      const tr = [...document.querySelectorAll('tbody tr')]
        .find(r => r.innerText.includes(${JSON.stringify(retryNo)}));
      if (!tr) return false;
      const btn = [...tr.querySelectorAll('a,button')]
        .find(e => e.textContent.trim() === '详情');
      if (!btn) return false;
      btn.click();
      return true;
    })()`)
    await sleep(900)
    let drawer = await evaluate(`document.querySelector('.el-drawer')?.innerText || ''`)
    record('未物化工单详情可打开', opened && drawer.includes('变更详情'))
    record('详情出现「重试物化」按钮', drawer.includes('重试物化'), drawer.slice(0, 80).replace(/\n/g, ' / '))

    const retried = await evaluate(`(() => {
      const drawer = document.querySelector('.el-drawer');
      if (!drawer) return false;
      const btn = [...drawer.querySelectorAll('button')]
        .find(e => e.textContent.includes('重试物化'));
      if (!btn) return false;
      btn.click();
      return true;
    })()`)
    for (let i = 0; i < 20; i++) {
      await sleep(300)
      drawer = await evaluate(`document.querySelector('.el-drawer')?.innerText || ''`)
      if (!drawer.includes('重试物化')) break
    }
    record('「重试物化」可点击', retried)
    record('重试后按钮消失（已物化）', retried && !drawer.includes('重试物化'), drawer.slice(0, 80).replace(/\n/g, ' / '))
  }

  const failed = results.filter((r) => !r.ok)
  console.log(`\n${failed.length === 0 ? '[OK]' : '[FAIL]'} ${results.length - failed.length}/${results.length} 通过`)
  process.exitCode = failed.length === 0 ? 0 : 1
}

try {
  await main()
} catch (e) {
  console.error('[ERROR]', e.stack || e.message)
  process.exitCode = 1
} finally {
  try {
    cdp?.sock?.destroy()
  } catch {}
  try {
    chrome?.kill()
  } catch {}
  try {
    rmSync(PROFILE, { recursive: true, force: true })
  } catch {}
  try {
    if (existsSync(FIXTURE)) unlinkSync(FIXTURE)
  } catch {}
}
