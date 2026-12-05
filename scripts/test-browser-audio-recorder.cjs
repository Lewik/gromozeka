const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

function jsFunSource(declarationName) {
  const file = path.join(__dirname, '../presentation/src/wasmJsMain/kotlin/com/gromozeka/presentation/services/BrowserClientAudioRecorder.kt');
  const kotlin = fs.readFileSync(file, 'utf8');
  const declaration = kotlin.indexOf(declarationName);
  assert.ok(declaration >= 0);
  const annotation = kotlin.lastIndexOf('@JsFun(', declaration);
  const tripleQuoted = kotlin.indexOf('"""', annotation);
  if (tripleQuoted >= 0 && tripleQuoted < declaration) {
    const start = tripleQuoted + 3;
    const end = kotlin.indexOf('"""', start);
    assert.ok(end < declaration);
    return kotlin.slice(start, end);
  }
  const start = kotlin.indexOf('"', annotation) + 1;
  const end = kotlin.lastIndexOf('"', declaration);
  assert.ok(annotation >= 0 && start > annotation && end < declaration);
  return kotlin.slice(start, end);
}

function recorderManagerSource() {
  return jsFunSource('private external fun createBrowserAudioRecorderManager');
}

function fixture() {
  let context;
  class FakeAudioContext {
    constructor() {
      context = this;
      this.state = 'suspended';
      this.suspends = 0;
      this.resumes = 0;
      this.audioWorklet = { addModule: async () => {} };
      this.suspendGate = null;
    }
    async resume() { this.resumes += 1; this.state = 'running'; }
    async suspend() {
      this.suspends += 1;
      if (this.suspendGate) await this.suspendGate;
      this.state = 'suspended';
    }
    async close() { this.state = 'closed'; }
  }
  const sandbox = {
    AudioContext: FakeAudioContext,
    Blob: class {},
    URL: { createObjectURL: () => 'blob:synthetic-worklet', revokeObjectURL: () => {} },
  };
  const createManager = vm.runInNewContext(`(${recorderManagerSource()})`, sandbox);
  return { manager: createManager(), get context() { return context; } };
}

async function requestedAudioConstraints(inputId) {
  let constraints;
  class FakeAudioWorkletNode {
    constructor() {
      this.port = { onmessage: null, postMessage: () => {} };
      this.onprocessorerror = null;
    }
    connect() {}
    disconnect() {}
  }
  const sourceNode = { connect() {}, disconnect() {} };
  const silentGain = { gain: { value: 1 }, connect() {}, disconnect() {} };
  const context = {
    sampleRate: 48_000,
    destination: {},
    createMediaStreamSource: () => sourceNode,
    createGain: () => silentGain,
  };
  const manager = {
    processorName: 'synthetic-recorder',
    begin: () => 1,
    ensureContext: async () => context,
    createStreamingResampler: () => ({ push: () => new Float32Array() }),
    release: async () => {},
  };
  const sandbox = {
    navigator: {
      mediaDevices: {
        getUserMedia: async requested => {
          constraints = requested;
          return { getTracks: () => [] };
        },
      },
    },
    performance: { now: () => 0 },
    AudioWorkletNode: FakeAudioWorkletNode,
    OfflineAudioContext: class {},
    FileReader: class {},
    Blob: class {},
  };
  const startRecording = vm.runInNewContext(
    `(${jsFunSource('private external fun startBrowserAudioRecording')})`,
    sandbox,
  );
  startRecording(manager, false, inputId, () => {}, () => {}, () => {}, error => { throw error; });
  await new Promise(resolve => setImmediate(resolve));
  return constraints;
}

function concatenate(parts) {
  const length = parts.reduce((total, part) => total + part.length, 0);
  const result = new Float32Array(length);
  let offset = 0;
  for (const part of parts) {
    result.set(part, offset);
    offset += part.length;
  }
  return result;
}

test('selected browser microphone is required by exact device id', async () => {
  const constraints = await requestedAudioConstraints('external-microphone');
  assert.equal(constraints.audio.deviceId.exact, 'external-microphone');
});

test('system default browser microphone omits the device constraint', async () => {
  const constraints = await requestedAudioConstraints('');
  assert.equal('deviceId' in constraints.audio, false);
});

test('streaming resampler is identical for contiguous and arbitrarily split input', () => {
  const { manager } = fixture();
  const samples = Float32Array.from({ length: 10_003 }, (_, index) =>
    Math.sin(index / 17) * 0.7 + Math.cos(index / 31) * 0.2);
  const contiguous = manager.createStreamingResampler(44_100, 16_000).push(samples);
  const splitResampler = manager.createStreamingResampler(44_100, 16_000);
  const split = concatenate([
    splitResampler.push(samples.slice(0, 1_337)),
    splitResampler.push(samples.slice(1_337, 5_433)),
    splitResampler.push(samples.slice(5_433, 5_434)),
    splitResampler.push(samples.slice(5_434)),
  ]);
  assert.deepEqual(Array.from(split), Array.from(contiguous));
});

test('streaming resampler keeps the exact long-run 48k to 16k sample count', () => {
  const { manager } = fixture();
  const resampler = manager.createStreamingResampler(48_000, 16_000);
  let outputSamples = 0;
  for (let offset = 0; offset < 480_000; offset += 4_096) {
    const size = Math.min(4_096, 480_000 - offset);
    outputSamples += resampler.push(new Float32Array(size)).length;
  }
  assert.equal(outputSamples, 160_000);
});

test('stopping Live does not suspend an earlier ordinary recording', async () => {
  const { manager } = fixture();
  const ordinary = manager.begin();
  const context = await manager.ensureContext();
  const live = manager.begin();
  assert.equal(await manager.ensureContext(), context);
  await manager.release(live);
  assert.equal(context.state, 'running');
  assert.equal(context.suspends, 0);
  await manager.release(ordinary);
  assert.equal(context.state, 'suspended');
  assert.equal(context.suspends, 1);
});

test('stopping ordinary recording does not suspend an earlier Live capture', async () => {
  const { manager } = fixture();
  const live = manager.begin();
  const context = await manager.ensureContext();
  const ordinary = manager.begin();
  await manager.release(ordinary);
  assert.equal(context.state, 'running');
  await manager.release(live);
  assert.equal(context.state, 'suspended');
});

test('duplicate cleanup never releases another capture', async () => {
  const { manager } = fixture();
  const first = manager.begin();
  const context = await manager.ensureContext();
  const second = manager.begin();
  await manager.release(second);
  await manager.release(second);
  assert.equal(context.suspends, 0);
  await manager.release(first);
  await manager.release(first);
  assert.equal(context.suspends, 1);
});

test('a capture starting during suspension is resumed after old cleanup', async () => {
  const { manager } = fixture();
  const old = manager.begin();
  const context = await manager.ensureContext();
  let releaseSuspend;
  context.suspendGate = new Promise(resolve => { releaseSuspend = resolve; });
  const cleanup = manager.release(old);
  assert.equal(context.suspends, 1);
  const next = manager.begin();
  await manager.ensureContext();
  releaseSuspend();
  await cleanup;
  assert.equal(context.state, 'running');
  assert.equal(context.resumes, 2);
  await manager.release(next);
  assert.equal(context.state, 'suspended');
});

test('cancel promise waits for browser microphone cleanup', async () => {
  let worklet;
  let releaseCleanup;
  let cleanupStarted = false;
  let trackStops = 0;
  class FakeAudioWorkletNode {
    constructor() {
      worklet = this;
      this.port = { onmessage: null, postMessage: () => {} };
      this.onprocessorerror = null;
    }
    connect() {}
    disconnect() {}
  }
  const sourceNode = { connect() {}, disconnect() {} };
  const silentGain = { gain: { value: 1 }, connect() {}, disconnect() {} };
  const context = {
    sampleRate: 48_000,
    destination: {},
    createMediaStreamSource: () => sourceNode,
    createGain: () => silentGain,
  };
  const manager = {
    processorName: 'synthetic-recorder',
    begin: () => 1,
    ensureContext: async () => context,
    createStreamingResampler: () => ({ push: () => new Float32Array() }),
    release: async () => {
      cleanupStarted = true;
      await new Promise(resolve => { releaseCleanup = resolve; });
    },
  };
  const sandbox = {
    navigator: { mediaDevices: { getUserMedia: async () => ({
      getTracks: () => [{ stop: () => { trackStops += 1; } }],
    }) } },
    performance: { now: () => 0 },
    AudioWorkletNode: FakeAudioWorkletNode,
    OfflineAudioContext: class {},
    FileReader: class {},
    Blob: class {},
  };
  const startRecording = vm.runInNewContext(
    `(${jsFunSource('private external fun startBrowserAudioRecording')})`,
    sandbox,
  );
  const handle = startRecording(manager, false, '', () => {}, () => {}, () => {}, () => {});
  await new Promise(resolve => setImmediate(resolve));
  worklet.port.onmessage({ data: { type: 'started' } });

  let cancelled = false;
  const cancellation = handle.cancel().then(() => { cancelled = true; });
  await new Promise(resolve => setImmediate(resolve));

  assert.equal(cleanupStarted, true);
  assert.equal(trackStops, 1);
  assert.equal(cancelled, false);
  releaseCleanup();
  await cancellation;
  assert.equal(cancelled, true);
});

test('cancel waits for delayed microphone acquisition and stops the late track', async () => {
  let resolveStream;
  let trackStops = 0;
  let releases = 0;
  class FakeAudioWorkletNode {
    constructor() {
      this.port = { onmessage: null, postMessage: () => {} };
      this.onprocessorerror = null;
    }
    connect() {}
    disconnect() {}
  }
  const context = {
    sampleRate: 48_000,
    destination: {},
    createMediaStreamSource: () => ({ connect() {}, disconnect() {} }),
    createGain: () => ({ gain: { value: 1 }, connect() {}, disconnect() {} }),
  };
  const manager = {
    processorName: 'synthetic-recorder',
    begin: () => 1,
    ensureContext: async () => context,
    createStreamingResampler: () => ({ push: () => new Float32Array() }),
    release: async () => { releases += 1; },
  };
  const sandbox = {
    navigator: { mediaDevices: { getUserMedia: () => new Promise(resolve => { resolveStream = resolve; }) } },
    performance: { now: () => 0 },
    AudioWorkletNode: FakeAudioWorkletNode,
    OfflineAudioContext: class {},
    FileReader: class {},
    Blob: class {},
  };
  const startRecording = vm.runInNewContext(
    `(${jsFunSource('private external fun startBrowserAudioRecording')})`,
    sandbox,
  );
  const handle = startRecording(manager, false, '', () => {}, () => {}, () => {}, () => {});
  await new Promise(resolve => setImmediate(resolve));

  let cancelled = false;
  const cancellation = handle.cancel().then(() => { cancelled = true; });
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(cancelled, false);
  assert.equal(trackStops, 0);
  assert.equal(releases, 0);

  resolveStream({ getTracks: () => [{ stop: () => { trackStops += 1; } }] });
  await cancellation;

  assert.equal(trackStops, 1);
  assert.equal(releases, 1);
  assert.equal(cancelled, true);
});
