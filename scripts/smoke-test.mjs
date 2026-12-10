/*
 * M0 自动验收脚本
 *
 * 用法：
 *   node scripts/smoke-test.mjs                     # 默认打 http://127.0.0.1:3000
 *   node scripts/smoke-test.mjs http://127.0.0.1:3001
 *
 * 它做的事：把所有走通一遍——HTTP 接口、WebSocket 握手、发消息、幂等、补拉、权限、错误码。
 * 每项打印 PASS / FAIL，最后给出总数，有失败时退出码为 1（方便以后接 CI）。
 *
 * 注意：它会真的往库里写几条消息（会话 2:3，bob 和 charlie），
 * 想清掉就执行：
 *   DELETE FROM message WHERE conversation_id = '2:3';
 *   DELETE FROM conversation WHERE id = '2:3';
 *
 * 为什么用 Node 而不是 JUnit：
 * 这是"端到端验收"，要验证的是真实 HTTP + 真实 WebSocket 的行为，
 * 用 JUnit 起一个 MockMvc 只能验到 Controller，验不到握手、帧、心跳这些真正容易出错的地方。
 * Node 自带 fetch 和 WebSocket，一个文件零依赖。
 */

const BASE = process.argv[2] || 'http://127.0.0.1:3000';
const WS_BASE = BASE.replace(/^http/, 'ws');

// 验收专用会话：bob(2) 和 charlie(3)。用这对是为了不打扰 alice 和 bob 的聊天记录
const CONV = '2:3';
const USER_A = 'bob';
const USER_B = 'charlie';
const PASSWORD = '123456';

let passed = 0;
let failed = 0;
const failures = [];

function check(name, ok, detail = '') {
  if (ok) {
    passed++;
    console.log(`  PASS  ${name}`);
  } else {
    failed++;
    failures.push(name + (detail ? `  -> ${detail}` : ''));
    console.log(`  FAIL  ${name}${detail ? '  -> ' + detail : ''}`);
  }
}

function section(title) {
  console.log(`\n${title}`);
}

async function login(username) {
  const r = await fetch(`${BASE}/api/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username, password: PASSWORD }),
  });
  if (!r.ok) throw new Error(`登录 ${username} 失败：${r.status}`);
  return r.json();
}

/** 连一条 WebSocket，等到 welcome 为止 */
function connect(token) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(`${WS_BASE}/ws?token=${encodeURIComponent(token)}`);
    const frames = [];
    const timer = setTimeout(() => reject(new Error('握手超时（10 秒没收到 welcome）')), 10000);

    ws.onmessage = (e) => {
      const f = JSON.parse(e.data);
      frames.push(f);
      if (f.type === 'welcome') {
        clearTimeout(timer);
        resolve({ ws, frames, welcome: f });
      }
    };
    ws.onerror = () => {
      clearTimeout(timer);
      reject(new Error('WebSocket 连接失败（token 或服务端有问题）'));
    };
  });
}

/** 发一帧并等指定 type 的回应（带超时，避免卡死） */
function request(conn, frame, expectType, timeoutMs = 5000) {
  return new Promise((resolve, reject) => {
    const before = conn.frames.length;
    const timer = setTimeout(() => reject(new Error(`等 ${expectType} 超时`)), timeoutMs);

    const poll = setInterval(() => {
      const fresh = conn.frames.slice(before).find((f) => f.type === expectType);
      if (fresh) {
        clearTimeout(timer);
        clearInterval(poll);
        resolve(fresh);
      }
    }, 30);

    conn.ws.send(JSON.stringify(frame));
  });
}

/**
 * 等某一帧出现（不主动发东西），用于验证推送。
 *
 * from 必须由调用方在"触发动作之前"取，否则会漏帧：
 * 推送可能在动作返回之后、这个函数被调用之前就已经到达，
 * 这时候如果还从"当前长度"开始截，就会把已经到的那一帧当成旧帧忽略掉，
 * 于是明明收到了也会超时。这个坑第一版就踩了。
 */
function waitFor(conn, predicate, from = 0, timeoutMs = 5000) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('等待推送超时')), timeoutMs);
    const poll = setInterval(() => {
      const hit = conn.frames.slice(from).find(predicate);
      if (hit) {
        clearTimeout(timer);
        clearInterval(poll);
        resolve(hit);
      }
    }, 30);
  });
}

/** 取"此刻已经收到几帧"，用作下一个 waitFor 的起点 */
function mark(conn) {
  return conn.frames.length;
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

(async () => {
  console.log(`目标服务：${BASE}`);
  console.log(`验收会话：${CONV}（${USER_A} ↔ ${USER_B}）`);

  // ---------- 一、健康检查与登录 ----------
  section('一、健康检查与登录');

  const ping = await fetch(`${BASE}/api/ping`);
  check('GET /api/ping 返回 200', ping.status === 200, `实际 ${ping.status}`);

  let alice, bob, charlie;
  try {
    alice = await login('alice');
    bob = await login(USER_A);
    charlie = await login(USER_B);
    check('三个演示账号都能登录', !!(alice.token && bob.token && charlie.token));
  } catch (e) {
    check('三个演示账号都能登录', false, e.message);
    console.log('\n登录就失败了，后面的用例没有意义。检查：数据库是否启动、application-local.yml 里的密码是否正确。');
    process.exit(1);
  }

  check('token 是三段式', alice.token.split('.').length === 3, alice.token);

  const badLogin = await fetch(`${BASE}/api/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username: 'alice', password: 'wrong' }),
  });
  check('密码错误返回 401', badLogin.status === 401, `实际 ${badLogin.status}`);

  // ---------- 二、HTTP 鉴权 ----------
  section('二、HTTP 鉴权');

  const noToken = await fetch(`${BASE}/api/users`);
  check('不带 token 访问 /api/users 返回 401', noToken.status === 401, `实际 ${noToken.status}`);

  const forged = await fetch(`${BASE}/api/users`, { headers: { Authorization: 'Bearer 1.9999999999.forged' } });
  check('伪造 token 返回 401', forged.status === 401, `实际 ${forged.status}`);

  const users = await (await fetch(`${BASE}/api/users`, { headers: { Authorization: `Bearer ${alice.token}` } })).json();
  check('/api/users 不含自己', !users.users.some((u) => u.username === 'alice'), JSON.stringify(users.users.map((u) => u.username)));
  check('/api/users 带 online 字段', users.users.every((u) => typeof u.online === 'boolean'));

  const refreshed = await fetch(`${BASE}/api/refresh`, { method: 'POST', headers: { Authorization: `Bearer ${alice.token}` } });
  check('POST /api/refresh 能换新 token', refreshed.status === 200);
  const newToken = (await refreshed.json()).token;
  const oldStillWorks = await fetch(`${BASE}/api/users`, { headers: { Authorization: `Bearer ${alice.token}` } });
  check('旧 token 在自身到期前仍然可用（滑动续期的取舍）', oldStillWorks.status === 200);
  check('新 token 和旧 token 不同', newToken !== alice.token);

  // ---------- 三、WebSocket 握手 ----------
  section('三、WebSocket 握手');

  let connBob, connCharlie;
  try {
    connBob = await connect(bob.token);
    check('合法 token 能建立连接并收到 welcome', true);
    check('welcome 带 user', connBob.welcome.user && connBob.welcome.user.username === USER_A, JSON.stringify(connBob.welcome.user));
    check('welcome 的 online 含自己', connBob.welcome.online.includes(bob.user.id), JSON.stringify(connBob.welcome.online));
  } catch (e) {
    check('合法 token 能建立连接并收到 welcome', false, e.message);
  }

  try {
    await new Promise((resolve, reject) => {
      const ws = new WebSocket(`${WS_BASE}/ws?token=1.9999999999.forged`);
      const t = setTimeout(() => reject(new Error('既没连上也没被拒')), 5000);
      ws.onopen = () => { clearTimeout(t); ws.close(); reject(new Error('伪造 token 竟然连上了')); };
      ws.onerror = () => { clearTimeout(t); resolve(); };
    });
    check('伪造 token 握手被拒', true);
  } catch (e) {
    check('伪造 token 握手被拒', false, e.message);
  }

  try {
    connCharlie = await connect(charlie.token);
    check('第二个用户能连上', true);
  } catch (e) {
    check('第二个用户能连上', false, e.message);
  }

  // ---------- 四、心跳 ----------
  section('四、心跳');

  try {
    const pong = await request(connBob, { type: 'ping', nonce: 'smoke-123' }, 'pong');
    check('ping 收到 pong', true);
    check('pong 原样带回 nonce', pong.nonce === 'smoke-123', pong.nonce);
    check('pong 带 server_time', typeof pong.server_time === 'number');
  } catch (e) {
    check('ping 收到 pong', false, e.message);
  }

  // ---------- 五、信封校验 ----------
  section('五、信封校验');

  const cases = [
    ['非 JSON 文本回 BAD_REQUEST', '这不是 JSON'],
    ['JSON 数组回 BAD_REQUEST', '[1,2,3]'],
    ['缺 type 回 BAD_REQUEST', JSON.stringify({ hello: 'world' })],
    ['未知 type 回 BAD_REQUEST', JSON.stringify({ type: 'nonsense' })],
  ];
  for (const [name, payload] of cases) {
    try {
      const err = await new Promise((resolve, reject) => {
        const before = connBob.frames.length;
        const t = setTimeout(() => reject(new Error('没有回 error 帧')), 5000);
        const poll = setInterval(() => {
          const hit = connBob.frames.slice(before).find((f) => f.type === 'error');
          if (hit) { clearTimeout(t); clearInterval(poll); resolve(hit); }
        }, 30);
        connBob.ws.send(payload);
      });
      check(name, err.error === 'BAD_REQUEST', JSON.stringify(err));
    } catch (e) {
      check(name, false, e.message);
    }
  }

  // ---------- 六、发消息与推送 ----------
  section('六、发消息与推送');

  const msgId = 'smoke-' + Date.now();
  let firstSeq = 0;
  try {
    const charlieMark = mark(connCharlie);   // 必须在发送之前取
    const ack = await request(connBob, {
      type: 'send',
      client_msg_id: msgId,
      conversation_id: CONV,
      content: '验收脚本的第一条消息',
    }, 'ack');
    check('发消息收到 ack', true);
    check('ack.duplicate 为 false', ack.duplicate === false);
    check('ack 带回 client_msg_id', ack.client_msg_id === msgId);
    firstSeq = ack.message.seq;
    check('分配到了正数 seq', firstSeq > 0, String(firstSeq));

    const pushed = await waitFor(connCharlie, (f) => f.type === 'message' && f.message.seq === firstSeq, charlieMark);
    check('对方实时收到这条消息', true);
    check('推送内容一致', pushed.message.content === '验收脚本的第一条消息');
  } catch (e) {
    check('对方实时收到这条消息', false, e.message);
  }

  try {
    const ack2 = await request(connBob, {
      type: 'send',
      client_msg_id: msgId,
      conversation_id: CONV,
      content: '同一条消息重发',
    }, 'ack');
    check('同一 client_msg_id 重发命中幂等（duplicate=true）', ack2.duplicate === true);
    check('重发返回的不是新消息（seq 不变）', ack2.message.seq === firstSeq, `${firstSeq} vs ${ack2.message.seq}`);
  } catch (e) {
    check('同一 client_msg_id 重发命中幂等（duplicate=true）', false, e.message);
  }

  const seq2 = await (async () => {
    try {
      const ack = await request(connBob, {
        type: 'send',
        client_msg_id: msgId + '-b',
        conversation_id: CONV,
        content: '第二条',
      }, 'ack');
      return ack.message.seq;
    } catch { return -1; }
  })();
  check('第二条消息的 seq 比第一条大 1', seq2 === firstSeq + 1, `${firstSeq} -> ${seq2}`);

  // ---------- 七、发消息的各种反例 ----------
  section('七、发消息的各种反例');

  const badSends = [
    ['会话 id 乱序 3:2 回 BAD_REQUEST', { type: 'send', client_msg_id: 'x1', conversation_id: '3:2', content: 'x' }, 'BAD_REQUEST'],
    ['往别人的会话 1:3 发回 FORBIDDEN', { type: 'send', client_msg_id: 'x2', conversation_id: '1:3', content: 'x' }, 'FORBIDDEN'],
    ['content 为空回 BAD_REQUEST', { type: 'send', client_msg_id: 'x3', conversation_id: CONV, content: '   ' }, 'BAD_REQUEST'],
    ['content 超 2000 字回 TOO_LONG', { type: 'send', client_msg_id: 'x4', conversation_id: CONV, content: '字'.repeat(2001) }, 'TOO_LONG'],
    ['缺 client_msg_id 回 BAD_REQUEST', { type: 'send', conversation_id: CONV, content: 'x' }, 'BAD_REQUEST'],
  ];
  for (const [name, frame, expect] of badSends) {
    try {
      const err = await request(connBob, frame, 'error');
      check(name, err.error === expect, `实际 ${err.error}`);
    } catch (e) {
      check(name, false, e.message);
    }
  }

  // ---------- 八、拉历史与分页 ----------
  section('八、拉历史与分页');

  const h1 = await (await fetch(`${BASE}/api/messages?conversation_id=${CONV}&after_seq=0&limit=200`, {
    headers: { Authorization: `Bearer ${bob.token}` },
  })).json();
  check('拉历史返回 200 且有消息数组', Array.isArray(h1.messages));
  check('拉到的消息 seq 单调递增', h1.messages.every((m, i) => i === 0 || m.seq > h1.messages[i - 1].seq));

  const h2 = await (await fetch(`${BASE}/api/messages?conversation_id=${CONV}&after_seq=${seq2}&limit=200`, {
    headers: { Authorization: `Bearer ${bob.token}` },
  })).json();
  check('after_seq 过滤生效（只返回更大的）', h2.messages.every((m) => m.seq > seq2), JSON.stringify(h2.messages.map((m) => m.seq)));

  const h3 = await (await fetch(`${BASE}/api/messages?conversation_id=${CONV}&after_seq=0&limit=1`, {
    headers: { Authorization: `Bearer ${bob.token}` },
  })).json();
  check('limit=1 时只返回 1 条', h3.messages.length === 1, String(h3.messages.length));
  check('limit 截断时 has_more 为 true', h3.has_more === true);
  check('last_seq 等于这一批最后一条的 seq', h3.last_seq === h3.messages[h3.messages.length - 1].seq);

  const h4 = await fetch(`${BASE}/api/messages?conversation_id=${CONV}`, { headers: { Authorization: `Bearer ${alice.token}` } });
  check('非参与者拉历史返回 403', h4.status === 403, `实际 ${h4.status}`);

  const h5 = await fetch(`${BASE}/api/messages?conversation_id=3:2`, { headers: { Authorization: `Bearer ${bob.token}` } });
  check('会话 id 乱序返回 400', h5.status === 400, `实际 ${h5.status}`);

  const h6 = await fetch(`${BASE}/api/messages`, { headers: { Authorization: `Bearer ${bob.token}` } });
  check('缺 conversation_id 返回 400（不是 500）', h6.status === 400, `实际 ${h6.status}`);

  // ---------- 九、上下线通知 ----------
  section('九、上下线通知');

  try {
    // 先取快照：charlie 断开和重连都会产生 presence 帧，可能在我们开始等之前就到
    const bobMark = mark(connBob);
    connCharlie.ws.close();
    await sleep(300);
    connCharlie = await connect(charlie.token);
    const presence = await waitFor(
      connBob,
      (f) => f.type === 'presence' && f.user_id === charlie.user.id && f.online === true,
      bobMark,
    );
    check('别人上线时收到 presence', presence.online === true, JSON.stringify(presence));
  } catch (e) {
    check('别人上线时收到 presence', false, e.message);
  }

  // ---------- 汇总 ----------
  if (connBob) connBob.ws.close();
  if (connCharlie) connCharlie.ws.close();

  console.log('\n' + '─'.repeat(48));
  console.log(`通过 ${passed} 项，失败 ${failed} 项`);
  if (failed) {
    console.log('\n失败项：');
    failures.forEach((f) => console.log('  - ' + f));
  }
  console.log('─'.repeat(48));
  process.exit(failed ? 1 : 0);
})().catch((e) => {
  console.error('\n脚本本身出错了：', e);
  process.exit(1);
});