// Preloaded into the embedded chiitiler renderer (NODE_OPTIONS=--import=...).
// chiitiler has no listen-address setting and binds every interface; this pins any listen()
// that gives no host to RENDERER_BIND_HOST (default 127.0.0.1), so the renderer — which fetches
// whatever style URL it is handed — is reachable only from inside the container. The preload
// is inherited by chiitiler's per-CPU worker processes.
import net from 'node:net';

const host = process.env.RENDERER_BIND_HOST || '127.0.0.1';
const listen = net.Server.prototype.listen;

net.Server.prototype.listen = function (...args) {
  const [first, second] = args;
  if (first !== null && typeof first === 'object' && !Array.isArray(first)) {
    if ('port' in first && first.host == null && first.path == null) {
      args[0] = { ...first, host };
    }
  } else if (typeof first === 'number' || (typeof first === 'string' && /^\d+$/.test(first))) {
    if (second == null) args[1] = host; // listen(port), listen(port, undefined, cb)
    else if (typeof second === 'function') args.splice(1, 0, host); // listen(port, cb)
  }
  return listen.apply(this, args);
};
