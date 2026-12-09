import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { createPortalServer } from '../../server/index.mjs';

const relay = createPortalServer();
relay.listen(0, '127.0.0.1');
await once(relay, 'listening');
try {
  const origin = 'http://127.0.0.1:' + relay.address().port;
  const checks = spawn(process.argv[2], ['--relay', origin], { stdio: 'inherit' });
  const [status] = await once(checks, 'exit');
  process.exitCode = status ?? 1;
} finally {
  const closed = once(relay, 'close');
  relay.close();
  relay.closeAllConnections();
  await closed;
}
