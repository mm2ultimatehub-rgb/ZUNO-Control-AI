export const STREAM_VIEWER_HTML = String.raw`<!doctype html>
<html lang="tr">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="referrer" content="no-referrer">
<title>ZUNO · Canlı ekran</title>
<style>
:root{color-scheme:dark;font-family:Inter,system-ui,sans-serif;background:#0b1214;color:#e6f2f2}
*{box-sizing:border-box}body{margin:0;min-height:100vh;display:grid;place-items:center;padding:20px}
main{width:min(100%,900px)}header{display:flex;align-items:center;justify-content:space-between;gap:16px;margin-bottom:16px}
h1{font-size:20px;margin:0;color:#a3f0f0}p{color:#84a0a0;font-size:13px;margin:6px 0 0}
#state{font-size:12px;border:1px solid #1b2c2e;border-radius:999px;padding:8px 12px;color:#a3f0f0}
video{width:100%;aspect-ratio:16/9;background:#05090a;border:1px solid #1b2c2e;border-radius:18px;object-fit:contain}
small{display:block;color:#84a0a0;margin-top:12px;line-height:1.5}
</style>
</head>
<body>
<main>
<header><div><h1>ZUNO · Canlı ekran</h1><p>Uçtan uca WebRTC video bağlantısı</p></div><span id="state">Bağlanıyor…</span></header>
<video id="screen" autoplay playsinline muted></video>
<small>Bu görüntü, Android cihazda ekran paylaşımı izni verildikten sonra aktarılır. Bağlantıyı kapatmak için sekmeyi kapatabilirsin.</small>
</main>
<script>
(() => {
 const state=document.getElementById("state"), video=document.getElementById("screen");
 const params=new URLSearchParams(location.search), sessionId=params.get("session_id"), token=params.get("token");
 if(!sessionId||!token){state.textContent="Geçersiz oturum";return;}
 const scheme=location.protocol==="https:"?"wss:":"ws:";
 const socket=new WebSocket(scheme+"//"+location.host+"/stream?session_id="+encodeURIComponent(sessionId)+"&token="+encodeURIComponent(token));
 const peer=new RTCPeerConnection({iceServers:[{urls:"stun:stun.l.google.com:19302"}]});
 const queued=[];
 const send=payload=>{if(socket.readyState===WebSocket.OPEN)socket.send(JSON.stringify({type:"signal",payload}));};
 peer.ontrack=event=>{video.srcObject=event.streams[0]||new MediaStream([event.track]);state.textContent="Video alınıyor";};
 peer.onicecandidate=event=>{if(event.candidate)send({type:"ice",candidate:event.candidate.candidate,sdpMid:event.candidate.sdpMid,sdpMLineIndex:event.candidate.sdpMLineIndex});};
 peer.onconnectionstatechange=()=>{state.textContent=peer.connectionState==="connected"?"Canlı":peer.connectionState;};
 socket.onopen=()=>{state.textContent="Cihazdan teklif bekleniyor";};
 socket.onmessage=async event=>{
  let message;try{message=JSON.parse(event.data);}catch{return;}
  const payload=message.payload||{};
  try{
   if(payload.type==="offer"){
    await peer.setRemoteDescription({type:"offer",sdp:payload.sdp});
    for(const candidate of queued.splice(0))await peer.addIceCandidate(candidate);
    const answer=await peer.createAnswer();await peer.setLocalDescription(answer);
    send({type:"answer",sdp:answer.sdp});state.textContent="Yanıt gönderildi";
   }else if(payload.type==="ice"){
    const candidate={candidate:payload.candidate,sdpMid:payload.sdpMid,sdpMLineIndex:payload.sdpMLineIndex};
    if(peer.remoteDescription)await peer.addIceCandidate(candidate);else queued.push(candidate);
   }else if(payload.type==="close"){state.textContent="Aktarım kapandı";socket.close();peer.close();}
   else if(payload.type==="status"){state.textContent=String(payload.status||"Bağlantı durumu değişti");}
  }catch(error){state.textContent="WebRTC hatası";console.error(error);}
 };
 socket.onerror=()=>{state.textContent="Sinyal bağlantısı başarısız";};
 socket.onclose=()=>{if(peer.connectionState!=="closed")state.textContent="Bağlantı kapandı";peer.close();};
})();
</script>
</body>
</html>`;
