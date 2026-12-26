// Run with Node.js 22.4+ alongside a local PushWeave instance.
import assert from 'node:assert/strict';
import { once } from 'node:events';

const key = process.env.PUSHWEAVE_ADMIN_KEY;
assert(key, 'Export the same PUSHWEAVE_ADMIN_KEY used to start PushWeave.');
const base = new URL('http://127.0.0.1:8080');
if (process.env.SERVER_PORT) base.port = process.env.SERVER_PORT;

async function api(path, auth, body) {
  const response = await fetch(new URL('/message/' + path, base), {
    method: body ? 'POST' : 'GET',
    headers: { Authorization: 'Bearer ' + auth, 'Content-Type': 'application/json' },
    body: body ? JSON.stringify(body) : undefined,
    signal: AbortSignal.timeout(5000),
    redirect: 'error'
  });
  assert(response.ok, path + ' returned HTTP ' + response.status);
  return (await response.json()).data;
}

const { token } = await api('token', key, { userId: 'alice' });
const ws = new WebSocket('ws://' + base.host + '/ws?token=' + encodeURIComponent(token));
const title = 'Hello ' + crypto.randomUUID();
const timeout = AbortSignal.timeout(8000);

try {
  await once(ws, 'open', { signal: timeout });
  console.log('Connected as alice');
  const arrived = new Promise((resolve, reject) => {
    timeout.addEventListener('abort', () => reject(new Error('No matching frame received')));
    ws.addEventListener('message', ({ data }) => {
      if (data === 'PONG') return;
      const message = JSON.parse(data);
      if (message.title === title) resolve(message);
    });
  });
  const sent = await api('send/users', key, {
    users: ['alice'], message: { type: 'NOTICE', title, requireAck: true }
  });
  const message = await arrived;
  assert.equal(message.id, sent.id);
  console.log('Received', message.id);
  ws.send(JSON.stringify({ type: 'ACK', id: message.id }));
  const unread = () => api('msg/getUnreadMessages', token);
  assert((await unread()).some(entry => entry.id === message.id));
  await api('msg/markAsRead', token, { msgIds: [message.id] });
  assert(!(await unread()).some(entry => entry.id === message.id));
  console.log('Acknowledged and marked as read');
} finally {
  ws.close();
}
