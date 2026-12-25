@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.gromozeka.presentation.services

import com.gromozeka.remote.protocol.MAX_LIVE_SCREEN_BASE64_CHARS
import kotlinx.coroutines.await
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlin.JsFun
import kotlin.js.JsAny
import kotlin.js.JsString
import kotlin.js.Promise

class BrowserLiveVoiceMedia : LiveVoiceMedia {
    private val inbox = Channel<String>(256)
    override val events = inbox.receiveAsFlow()
    private val peer = browserLivePeer { event ->
        if (inbox.trySend(event).isFailure) inbox.close(IllegalStateException("Live event delivery stopped"))
    }

    override suspend fun createOffer(): String = browserLiveOffer(peer).await().toString()
    override suspend fun acceptAnswer(sdp: String) { browserLiveAnswer(peer, sdp).await() }
    override fun send(event: String) = browserLiveSend(peer, event)
    override suspend fun shareScreen() { browserLiveShareScreen(peer).await() }
    override suspend fun stopScreen() { browserLiveStopScreen(peer).await() }
    override suspend fun screenJpegBase64(): String? = browserLiveScreenJpeg(peer, MAX_LIVE_SCREEN_BASE64_CHARS).await()?.toString()
    override fun close() {
        browserLiveClose(peer)
        inbox.close()
    }
}

@JsFun("""
(callback) => {
  const pc = new RTCPeerConnection();
  const channel = pc.createDataChannel('oai-events');
  const speaker = new Audio();
  speaker.autoplay = true;
  const peer = {pc, channel, speaker, input: null, screen: null, video: null, closed: false};
  peer.screenChanged = (sharing) => {
    if (!peer.closed) callback(JSON.stringify({type:'client.screen_changed', sharing}));
  };
  peer.error = (message) => {
    if (!peer.closed) callback(JSON.stringify({type:'error', error:{message}}));
  };
  pc.addEventListener('track', (event) => {
    if (event.track.kind !== 'audio' || peer.closed) return;
    speaker.srcObject = new MediaStream([event.track]);
    speaker.play().catch(error => peer.error(error.message));
  });
  pc.addEventListener('connectionstatechange', () => {
    if (pc.connectionState === 'failed') peer.error('Live WebRTC connection failed');
  });
  channel.addEventListener('message', event => callback(event.data));
  channel.addEventListener('close', () => peer.error('Live data channel closed'));
  return peer;
}
""")
private external fun browserLivePeer(callback: (String) -> Unit): JsAny

@JsFun("""
async (peer) => {
  const input = await navigator.mediaDevices.getUserMedia({audio: {echoCancellation: true, noiseSuppression: true}});
  if (peer.closed) { input.getTracks().forEach(track => track.stop()); throw new Error('Live call closed'); }
  peer.input = input;
  for (const track of input.getAudioTracks()) peer.pc.addTrack(track, input);
  peer.video = peer.pc.addTransceiver('video', {direction:'sendonly'});
  const codecs = RTCRtpSender.getCapabilities('video')?.codecs ?? [];
  const h264 = codecs.filter(codec => codec.mimeType.toLowerCase() === 'video/h264');
  if (h264.length) peer.video.setCodecPreferences(h264);
  await peer.pc.setLocalDescription(await peer.pc.createOffer());
  if (peer.pc.iceGatheringState !== 'complete') await new Promise((resolve, reject) => {
    const finish = (error) => {
      clearTimeout(timer);
      peer.pc.removeEventListener('icegatheringstatechange', change);
      error ? reject(error) : resolve();
    };
    const change = () => { if (peer.pc.iceGatheringState === 'complete') finish(); };
    const timer = setTimeout(() => finish(new Error('Live ICE negotiation timed out')), 12000);
    peer.pc.addEventListener('icegatheringstatechange', change);
    change();
  });
  return peer.pc.localDescription.sdp;
}
""")
private external fun browserLiveOffer(peer: JsAny): Promise<JsAny?>

@JsFun("(peer, sdp) => peer.pc.setRemoteDescription({type:'answer', sdp})")
private external fun browserLiveAnswer(peer: JsAny, sdp: String): Promise<JsAny?>

@JsFun("""
async (peer) => {
  if (peer.video?.currentDirection !== 'sendonly') throw new Error('The Live connection did not negotiate screen video');
  if (!navigator.mediaDevices?.getDisplayMedia) throw new Error('Screen sharing requires a browser that supports it on this site');
  const source = await navigator.mediaDevices.getDisplayMedia({video:{frameRate:{ideal:12,max:24}},audio:false});
  const track = source.getVideoTracks()[0];
  if (!track || peer.closed) {
    source.getTracks().forEach(candidate => candidate.stop());
    return;
  }
  const stop = async () => {
    if (peer.screen !== track) return;
    peer.screen = null;
    track.stop();
    peer.screenChanged(false);
    if (!peer.closed) await peer.video.sender.replaceTrack(null);
  };
  try {
    await peer.video.sender.replaceTrack(track);
    if (peer.closed || track.readyState !== 'live') { track.stop(); return; }
    peer.screen = track;
    peer.stopScreen = stop;
    track.addEventListener('ended', () => stop().catch(error => peer.error(error.message)), {once:true});
    peer.screenChanged(true);
  } catch (error) { track.stop(); throw error; }
}
""")
private external fun browserLiveShareScreen(peer: JsAny): Promise<JsAny?>

@JsFun("async (peer) => { await peer.stopScreen?.(); }")
private external fun browserLiveStopScreen(peer: JsAny): Promise<JsAny?>

@JsFun("""
async (peer, maxChars) => {
  const track = peer.screen;
  if (!track || peer.closed || track.readyState !== 'live' || track.muted) return null;
  if (!globalThis.ImageCapture) throw new Error('This browser cannot take a still from the shared screen');
  let timer, expired = false, bitmap;
  try {
    bitmap = await Promise.race([
      new ImageCapture(track).grabFrame().then(frame => {
        if (expired) { frame.close(); return null; }
        return frame;
      }),
      new Promise(resolve => { timer = setTimeout(() => { expired = true; resolve(null); }, 900); })
    ]);
    if (!bitmap || peer.closed || peer.screen !== track || track.readyState !== 'live') return null;
    const canvas = document.createElement('canvas');
    const context = canvas.getContext('2d');
    if (!context) throw new Error('Cannot encode the shared screen');
    for (const edge of [1920, 1440, 1024]) {
      const scale = Math.min(1, edge / Math.max(bitmap.width, bitmap.height));
      canvas.width = Math.max(1, Math.round(bitmap.width * scale));
      canvas.height = Math.max(1, Math.round(bitmap.height * scale));
      context.drawImage(bitmap, 0, 0, canvas.width, canvas.height);
      const prefix = 'data:image/jpeg;base64,';
      const jpeg = canvas.toDataURL('image/jpeg', 0.85);
      if (!jpeg.startsWith(prefix)) throw new Error('The browser did not return a screen JPEG');
      if (jpeg.length - prefix.length <= maxChars) return jpeg.slice(prefix.length);
    }
    throw new Error('The shared screen JPEG is too large');
  } finally {
    clearTimeout(timer);
    bitmap?.close();
  }
}
""")
private external fun browserLiveScreenJpeg(peer: JsAny, maxChars: Int): Promise<JsString?>

@JsFun("(peer, event) => peer.channel.send(event)")
private external fun browserLiveSend(peer: JsAny, event: String)

@JsFun("""
(peer) => {
  peer.closed = true;
  peer.screen?.stop();
  peer.screen = null;
  if (peer.input) peer.input.getTracks().forEach(track => track.stop());
  peer.channel.close();
  peer.pc.close();
  peer.speaker.srcObject = null;
}
""")
private external fun browserLiveClose(peer: JsAny)
