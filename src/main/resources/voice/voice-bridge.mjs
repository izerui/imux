#!/usr/bin/env node
/**
 * imux 语音听写桥：在 Node 进程内加载搜狗安装目录中的原生识别模块，
 * 经 stdio JSON-lines 与插件主进程通信。不复制、不修改搜狗的任何文件。
 *
 * 用法：
 *   node --force-node-api-uncaught-exceptions-policy=true voice-bridge.mjs \
 *     --app-root=<搜狗 .app 根目录或 Windows 安装目录> \
 *     --product-version=<版本> --product-id=macos_trunk|windows_trunk \
 *     --language=zh-cmn-Hans-CN
 *
 * 输入（stdin，每行一个 JSON）：
 *   {"type":"start"} {"type":"stop"} {"type":"cancel"} {"type":"shutdown"}
 *   {"type":"audio","pcm":"<base64 Int16 LE PCM 48k 单声道>"}（预留，本期不发送）
 * 输出（stdout，每行一个 JSON）：
 *   ready | started | volume | temp | final | error | complete
 * 日志写 stderr；stdout 只输出协议行。
 */
'use strict';

import { createRequire } from 'node:module';
import readline from 'node:readline';
import os from 'node:os';

const require = createRequire(import.meta.url);

function parseArgs(argv) {
  const out = {};
  for (const a of argv.slice(2)) {
    const m = a.match(/^--([\w-]+)=(.*)$/);
    if (m) out[m[1]] = m[2];
  }
  return out;
}
const args = parseArgs(process.argv);
const APP_ROOT = args['app-root'];
const PRODUCT_VERSION = args['product-version'] || '1.0.12';
const PRODUCT_ID = args['product-id'] || (process.platform === 'win32' ? 'windows_trunk' : 'macos_trunk');
const LANGUAGE = args.language || 'zh-cmn-Hans-CN';

if (!APP_ROOT) {
  process.stderr.write('missing --app-root\n');
  process.exit(2);
}

const isMac = process.platform === 'darwin';
const isWindows = process.platform === 'win32';
const archDir =
  isMac ? (process.arch === 'arm64' ? 'darwin-arm64' : 'darwin-x64')
    : isWindows ? 'win32-x64' : '';
if (!archDir) {
  process.stderr.write(`unsupported platform: ${process.platform}\n`);
  process.exit(2);
}
const RESOURCES = isMac ? `${APP_ROOT}/Contents/Resources` : `${APP_ROOT}/Resources`;
const TENCENT = `${RESOURCES}/app.asar.unpacked/node_modules/@tencent`;
const ASR_NODE = `${TENCENT}/sogou_native_nsrss_pc/prebuilds/${archDir}/@tencent+sogou_native_nsrss_pc.node`;

function emit(event) {
  process.stdout.write(JSON.stringify(event) + '\n');
}
function log(msg) {
  process.stderr.write(`[voice-bridge] ${msg}\n`);
}

let native;
let audioPkg;
let utilPkg;
try {
  native = require(ASR_NODE);
  audioPkg = require(`${TENCENT}/sogou_native_audio_pc`);
  utilPkg = require(`${TENCENT}/sogou_native_util_pc`);
} catch (e) {
  emit({ type: 'error', code: 'MODULE_LOAD_FAILED', message: `${e.message}` });
  process.exit(3);
}

// ---- 会话状态 ----
const S_IDLE = 'idle';
const S_STARTING = 'starting';
const S_RECORDING = 'recording';
const S_STOPPING = 'stopping';
let state = S_IDLE;
let engine = null;
let recorder = null;
let discardFinals = false;
let lastVolumeAt = 0;

function cleanup() {
  try {
    recorder?.stop();
  } catch {}
  recorder = null;
  try {
    engine?.release();
  } catch {}
  engine = null;
}

function fail(code, message) {
  emit({ type: 'error', code, message: String(message) });
  try {
    cleanup();
  } catch {}
  state = S_IDLE;
}

function rmsVolume(buf) {
  // 每 480 个采样抽一个，足够反映音量
  let sum = 0;
  let n = 0;
  for (let i = 0; i + 1 < buf.length; i += 960) {
    const v = buf.readInt16LE(i);
    sum += v * v;
    n += 1;
  }
  if (n === 0) return 0;
  return Math.min(1, Math.sqrt(sum / n) / 8000);
}

async function start() {
  if (state !== S_IDLE) return;
  state = S_STARTING;
  discardFinals = false;

  const backend = audioPkg.getDefaultBackend();
  if (!audioPkg.hasMicrophonePermission(backend)) {
    let granted = false;
    try {
      granted = await audioPkg.requestMicrophonePermission(backend);
    } catch (e) {
      fail('MIC_PERMISSION_ERROR', e.message);
      return;
    }
    if (!granted) {
      fail('MIC_PERMISSION_DENIED', '没有麦克风权限');
      return;
    }
  }

  let deviceUuid = '';
  try {
    deviceUuid = utilPkg.BeaconSDK.getDeviceUUID() || '';
  } catch (e) {
    log(`getDeviceUUID failed: ${e.message}`);
  }

  engine = new native.SGAsrEngine();
  engine.setStartCallback(() => log('engine started'));
  engine.setResultCallback((r) => {
    const temp = r?.tempResult ?? '';
    const stable = r?.stableResult ?? '';
    if (temp) emit({ type: 'temp', text: temp });
    if (stable) {
      if (!discardFinals) emit({ type: 'final', text: stable });
    }
  });
  engine.setErrorCallback((code, msg) => fail('ENGINE_ERROR', `${code}: ${msg}`));
  engine.setCompleteCallback(() => {
    emit({ type: 'complete' });
    cleanup();
    state = S_IDLE;
  });

  const params = {
    language: LANGUAGE,
    model: 'default',
    puncMode: 'NORMAL_PUNCTUATION',
    vadEngine: 'DEFAULT',
    vadMode: 'CONTINUOUS',
    vadDuration: 5000,
    singleUtterance: false,
    interimResults: true,
    traditionalChinese: false,
    sampleRate: 48000,
    channel: 1,
    bitDepth: 16,
    productCategory: 'sogou_ime',
    productId: PRODUCT_ID,
    productVersion: PRODUCT_VERSION,
    deviceUuid,
    deviceCategory: 'pc',
    osCategory: process.platform,
    osVersion: os.release(),
    networkType: 'WIFI',
    enableConvertNumber: true,
  };

  const initRet = engine.initialize(params);
  if (initRet !== 0) {
    fail('ENGINE_INIT_FAILED', `initialize 返回 ${initRet}`);
    return;
  }

  recorder = new audioPkg.AudioRecorder({ sampleRate: 48000, channels: 1, bitsPerSample: 16 });
  recorder.on('data', (buf) => {
    if (state !== S_RECORDING || !engine) return;
    const now = Date.now();
    if (now - lastVolumeAt > 100) {
      lastVolumeAt = now;
      emit({ type: 'volume', value: Math.round(rmsVolume(buf) * 100) / 100 });
    }
    const pcm = new Int16Array(buf.buffer, buf.byteOffset, buf.length / 2);
    try {
      engine.writeAudio(pcm);
    } catch (e) {
      fail('WRITE_AUDIO_ERROR', e.message);
    }
  });
  recorder.on('error', (e) => fail('RECORDER_ERROR', e?.message || String(e)));

  const startRet = engine.start();
  if (startRet !== 0) {
    fail('ENGINE_START_FAILED', `start 返回 ${startRet}`);
    return;
  }
  recorder.start();
  state = S_RECORDING;
  emit({ type: 'started' });
}

function stop(discard) {
  if (state !== S_RECORDING && state !== S_STARTING) return;
  discardFinals = discard === true;
  state = S_STOPPING;
  try {
    recorder?.stop();
  } catch {}
  try {
    engine?.stop();
  } catch (e) {
    fail('ENGINE_STOP_ERROR', e.message);
  }
  // 兜底：complete 回调若 8 秒不来，自行回收并回到空闲
  setTimeout(() => {
    if (state === S_STOPPING) {
      log('complete timeout, force cleanup');
      cleanup();
      state = S_IDLE;
      emit({ type: 'complete' });
    }
  }, 8000).unref?.();
}

// ---- stdin 命令 ----
const rl = readline.createInterface({ input: process.stdin });
rl.on('line', (line) => {
  let msg;
  try {
    msg = JSON.parse(line);
  } catch {
    return;
  }
  switch (msg.type) {
    case 'start':
      start();
      break;
    case 'stop':
      stop(false);
      break;
    case 'cancel':
      stop(true);
      break;
    case 'shutdown':
      try {
        cleanup();
      } catch {}
      process.exit(0);
    default:
      break;
  }
});

process.on('uncaughtException', (e) => fail('BRIDGE_EXCEPTION', e.stack || e.message));
process.on('SIGTERM', () => process.exit(0));
process.on('SIGINT', () => process.exit(0));

emit({ type: 'ready' });
