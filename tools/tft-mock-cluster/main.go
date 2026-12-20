package main

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"hash/crc32"
	"image"
	"image/color"
	"image/jpeg"
	"io"
	"log"
	"net"
	"net/http"
	"sync"
	"sync/atomic"
	"time"
)

const (
	tftWidth          = 800
	tftHeight         = 480
	udpMaxJpegBytes   = 30_000
	udpFirstChunkData = 1006
	udpNextChunkData  = 1008
	aesKeyString      = "Z7in5HGAGFdXXU6ZfDc8lIff4iwLY01o" // 32-byte AES-256 key, zero 16-byte IV
)

// Stats tracks live transport and decode metrics.
type Stats struct {
	FramesOK      uint64  `json:"frames_ok"`
	FramesDropped uint64  `json:"frames_dropped"`
	CRCErrors     uint64  `json:"crc_errors"`
	DecryptErrors uint64  `json:"decrypt_errors"`
	LastFrameSize int     `json:"last_frame_bytes"`
	FPS           float64 `json:"fps"`
	AvgPaceUs     int64   `json:"avg_pace_us"`
	TCPConnected  bool    `json:"tcp_connected"`
	TCPPeer       string  `json:"tcp_peer"`
	LastTCPHex    string  `json:"last_tcp_hex"`
}

// FrameHub broadcasts decoded JPEG frames to connected browser MJPEG clients.
type FrameHub struct {
	mu      sync.RWMutex
	latest  []byte
	clients map[chan []byte]struct{}

	framesOK      atomic.Uint64
	framesDropped atomic.Uint64
	crcErrors     atomic.Uint64
	decryptErrors atomic.Uint64
	lastSize      atomic.Int64
	avgPaceNs     atomic.Int64

	fpsMu      sync.Mutex
	frameTimes []time.Time

	tcpMu      sync.RWMutex
	tcpPeer    string
	lastTCPHex string
}

func NewFrameHub() *FrameHub {
	return &FrameHub{
		clients: make(map[chan []byte]struct{}),
	}
}

func (h *FrameHub) Publish(jpegBytes []byte) {
	cp := make([]byte, len(jpegBytes))
	copy(cp, jpegBytes)

	h.framesOK.Add(1)
	h.lastSize.Store(int64(len(cp)))

	now := time.Now()
	h.fpsMu.Lock()
	h.frameTimes = append(h.frameTimes, now)
	cutoff := now.Add(-2 * time.Second)
	trim := 0
	for trim < len(h.frameTimes) && h.frameTimes[trim].Before(cutoff) {
		trim++
	}
	h.frameTimes = h.frameTimes[trim:]
	h.fpsMu.Unlock()

	h.mu.Lock()
	h.latest = cp
	for ch := range h.clients {
		select {
		case ch <- cp:
		default:
			// Drop oldest frame for slow browser clients
			select {
			case <-ch:
			default:
			}
			select {
			case ch <- cp:
			default:
			}
		}
	}
	h.mu.Unlock()
}

func (h *FrameHub) Subscribe() (chan []byte, []byte) {
	ch := make(chan []byte, 2)
	h.mu.Lock()
	h.clients[ch] = struct{}{}
	initial := h.latest
	h.mu.Unlock()
	return ch, initial
}

func (h *FrameHub) Unsubscribe(ch chan []byte) {
	h.mu.Lock()
	delete(h.clients, ch)
	close(ch)
	h.mu.Unlock()
}

func (h *FrameHub) Snapshot() Stats {
	now := time.Now()
	h.fpsMu.Lock()
	cutoff := now.Add(-2 * time.Second)
	trim := 0
	for trim < len(h.frameTimes) && h.frameTimes[trim].Before(cutoff) {
		trim++
	}
	h.frameTimes = h.frameTimes[trim:]
	var fps float64
	if len(h.frameTimes) >= 2 {
		span := h.frameTimes[len(h.frameTimes)-1].Sub(h.frameTimes[0]).Seconds()
		if span > 0 {
			fps = float64(len(h.frameTimes)-1) / span
		}
	}
	h.fpsMu.Unlock()

	h.tcpMu.RLock()
	peer := h.tcpPeer
	lastHex := h.lastTCPHex
	h.tcpMu.RUnlock()

	return Stats{
		FramesOK:      h.framesOK.Load(),
		FramesDropped: h.framesDropped.Load(),
		CRCErrors:     h.crcErrors.Load(),
		DecryptErrors: h.decryptErrors.Load(),
		LastFrameSize: int(h.lastSize.Load()),
		FPS:           fps,
		AvgPaceUs:     h.avgPaceNs.Load() / 1000,
		TCPConnected:  peer != "",
		TCPPeer:       peer,
		LastTCPHex:    lastHex,
	}
}

// decryptChunk decrypts a single AES-256-CBC packet (zero IV) and strips PKCS5 padding.
func decryptChunk(block cipher.Block, pkt []byte) ([]byte, error) {
	if len(pkt) == 0 || len(pkt)%aes.BlockSize != 0 {
		return nil, fmt.Errorf("ciphertext length %d not a multiple of 16", len(pkt))
	}
	dst := make([]byte, len(pkt))
	iv := make([]byte, aes.BlockSize) // 16 zero bytes
	cipher.NewCBCDecrypter(block, iv).CryptBlocks(dst, pkt)

	pad := int(dst[len(dst)-1])
	if pad == 0 || pad > aes.BlockSize || pad > len(dst) {
		return nil, fmt.Errorf("invalid PKCS5 padding byte: %d", pad)
	}
	for i := len(dst) - pad; i < len(dst); i++ {
		if dst[i] != byte(pad) {
			return nil, errors.New("corrupt PKCS5 padding")
		}
	}
	return dst[:len(dst)-pad], nil
}

// encryptChunk encrypts a single plaintext chunk with AES-256-CBC (zero IV) + PKCS5 padding.
func encryptChunk(block cipher.Block, plain []byte) []byte {
	pad := aes.BlockSize - (len(plain) % aes.BlockSize)
	padded := make([]byte, len(plain)+pad)
	copy(padded, plain)
	for i := len(plain); i < len(padded); i++ {
		padded[i] = byte(pad)
	}
	out := make([]byte, len(padded))
	iv := make([]byte, aes.BlockSize)
	cipher.NewCBCEncrypter(block, iv).CryptBlocks(out, padded)
	return out
}

// isFrameStart detects Chunk 0: [4B BE totalLen][0xFF 0xD8 ...] with expected chunk size.
func isFrameStart(plain []byte) (int, bool) {
	if len(plain) < 6 {
		return 0, false
	}
	totalLen := int(binary.BigEndian.Uint32(plain[0:4]))
	if totalLen < 2 || totalLen >= udpMaxJpegBytes {
		return 0, false
	}
	if plain[4] != 0xFF || plain[5] != 0xD8 {
		return 0, false
	}
	// Single-packet frame: 4B len + totalLen + 4B CRC32
	if totalLen <= udpFirstChunkData && len(plain) == 4+totalLen+4 {
		return totalLen, true
	}
	// Multi-packet frame Chunk 0: 4B len + 1006B JPEG prefix = 1010B
	if totalLen > udpFirstChunkData && len(plain) == 4+udpFirstChunkData {
		return totalLen, true
	}
	return 0, false
}

func runUDPReceiver(addr string, block cipher.Block, hub *FrameHub) {
	udpAddr, err := net.ResolveUDPAddr("udp4", addr)
	if err != nil {
		log.Fatalf("[UDP] resolve error: %v", err)
	}
	conn, err := net.ListenUDP("udp4", udpAddr)
	if err != nil {
		log.Fatalf("[UDP] listen error on %s: %v", addr, err)
	}
	defer conn.Close()
	_ = conn.SetReadBuffer(256 * 1024)
	log.Printf("[UDP] Listening for NS400Z encrypted JPEG chunks on %s", addr)

	var (
		inFrame     bool
		expectedLen int
		frameBuf    = make([]byte, 0, udpMaxJpegBytes+4)
		lastPktTime time.Time
		paceEMA     float64
	)

	buf := make([]byte, 4096)
	for {
		n, _, err := conn.ReadFromUDP(buf)
		if err != nil {
			log.Printf("[UDP] read error: %v", err)
			continue
		}

		now := time.Now()
		if !lastPktTime.IsZero() {
			gap := now.Sub(lastPktTime)
			if gap < 20*time.Millisecond {
				if paceEMA == 0 {
					paceEMA = float64(gap.Nanoseconds())
				} else {
					paceEMA = paceEMA*0.85 + float64(gap.Nanoseconds())*0.15
				}
				hub.avgPaceNs.Store(int64(paceEMA))
			}
		}
		lastPktTime = now

		plain, err := decryptChunk(block, buf[:n])
		if err != nil {
			hub.decryptErrors.Add(1)
			continue
		}

		if startLen, ok := isFrameStart(plain); ok {
			if inFrame {
				// Previous frame missed a trailing chunk; resync cleanly.
				hub.framesDropped.Add(1)
			}
			inFrame = true
			expectedLen = startLen
			frameBuf = append(frameBuf[:0], plain[4:]...)
		} else if inFrame {
			frameBuf = append(frameBuf, plain...)
		} else {
			// Mid-frame fragment received before seeing Chunk 0
			continue
		}

		targetBytes := expectedLen + 4 // JPEG + 4-byte BE CRC32
		if len(frameBuf) < targetBytes {
			continue
		}
		if len(frameBuf) > targetBytes {
			hub.framesDropped.Add(1)
			inFrame = false
			frameBuf = frameBuf[:0]
			continue
		}

		jpegBytes := frameBuf[:expectedLen]
		wantCRC := binary.BigEndian.Uint32(frameBuf[expectedLen:targetBytes])
		gotCRC := crc32.ChecksumIEEE(jpegBytes)
		inFrame = false

		if gotCRC != wantCRC {
			hub.crcErrors.Add(1)
			log.Printf("[UDP] CRC32 mismatch: got 0x%08x want 0x%08x (len=%d)", gotCRC, wantCRC, expectedLen)
			continue
		}

		hub.Publish(jpegBytes)
	}
}

func runTCPControlServer(addr string, hub *FrameHub, sendMirrorOnConnect bool) {
	ln, err := net.Listen("tcp4", addr)
	if err != nil {
		log.Fatalf("[TCP] listen error on %s: %v", addr, err)
	}
	defer ln.Close()
	log.Printf("[TCP] Listening for NS400Z control channel on %s", addr)

	for {
		conn, err := ln.Accept()
		if err != nil {
			log.Printf("[TCP] accept error: %v", err)
			continue
		}
		go handleTCPClient(conn, hub, sendMirrorOnConnect)
	}
}

func handleTCPClient(conn net.Conn, hub *FrameHub, sendMirrorOnConnect bool) {
	defer conn.Close()
	peer := conn.RemoteAddr().String()
	log.Printf("[TCP] Client connected: %s", peer)

	hub.tcpMu.Lock()
	hub.tcpPeer = peer
	hub.tcpMu.Unlock()

	defer func() {
		log.Printf("[TCP] Client disconnected: %s", peer)
		hub.tcpMu.Lock()
		if hub.tcpPeer == peer {
			hub.tcpPeer = ""
		}
		hub.tcpMu.Unlock()
	}()

	// Optional MIRRORING_STATE active frame: [type=0x00, group=0x02, cmd=0x04, payloadLenHi, payloadLenLo, active=0x01].
	// TftTcpCodec.decodeNextFrame expects payload-only length (0x0001) on cluster->phone requests.
	if sendMirrorOnConnect {
		mirrorOn := []byte{0x00, 0x02, 0x04, 0x00, 0x01, 0x01}
		if _, err := conn.Write(mirrorOn); err != nil {
			log.Printf("[TCP] failed sending initial MIRRORING_STATE: %v", err)
		} else {
			log.Printf("[TCP] Sent MIRRORING_STATE active: %s", hex.EncodeToString(mirrorOn))
		}
	}

	buf := make([]byte, 2048)
	for {
		n, err := conn.Read(buf)
		if err != nil {
			if !errors.Is(err, io.EOF) {
				log.Printf("[TCP] read error from %s: %v", peer, err)
			}
			return
		}
		raw := buf[:n]
		hexStr := hex.EncodeToString(raw)
		hub.tcpMu.Lock()
		hub.lastTCPHex = hexStr
		hub.tcpMu.Unlock()

		if n >= 5 {
			pktLen := binary.BigEndian.Uint16(raw[3:5])
			log.Printf("[TCP] RX %dB | type=0x%02x group=0x%02x cmd=0x%02x lenField=%d | %s",
				n, raw[0], raw[1], raw[2], pktLen, hexStr)
		} else {
			log.Printf("[TCP] RX %dB | %s", n, hexStr)
		}
	}
}

// runSelfTest sends animated encrypted 800x480 test frames over UDP to verify the full pipeline locally.
func runSelfTest(targetUDP string, block cipher.Block) {
	time.Sleep(400 * time.Millisecond)
	conn, err := net.Dial("udp4", targetUDP)
	if err != nil {
		log.Printf("[SELFTEST] dial error: %v", err)
		return
	}
	defer conn.Close()
	log.Printf("[SELFTEST] Streaming animated encrypted test frames to %s at ~12 FPS", targetUDP)

	img := image.NewRGBA(image.Rect(0, 0, tftWidth, tftHeight))
	var jpegBuf bytes.Buffer
	tick := 0

	ticker := time.NewTicker(83 * time.Millisecond)
	defer ticker.Stop()

	for range ticker.C {
		// Fill canvas solid black, draw moving bar inside LEFT_COCKPIT (34, 66, 448, 320)
		for i := range img.Pix {
			img.Pix[i] = 0
		}
		// Alpha = 255
		for i := 3; i < len(img.Pix); i += 4 {
			img.Pix[i] = 255
		}
		for y := 66; y < 320; y++ {
			for x := 34; x < 448; x++ {
				c := color.RGBA{R: 18, G: 24, B: 38, A: 255}
				if x == 34 || x == 447 || y == 66 || y == 319 {
					c = color.RGBA{R: 0, G: 229, B: 255, A: 255}
				} else {
					barX := 44 + (tick*6)%370
					if x >= barX && x < barX+32 {
						c = color.RGBA{R: 255, G: 59, B: 48, A: 255}
					}
				}
				img.SetRGBA(x, y, c)
			}
		}

		jpegBuf.Reset()
		if err := jpeg.Encode(&jpegBuf, img, &jpeg.Options{Quality: 70}); err != nil {
			continue
		}
		raw := jpegBuf.Bytes()
		if len(raw) >= udpMaxJpegBytes {
			continue
		}
		crc := crc32.ChecksumIEEE(raw)
		var crcBytes [4]byte
		binary.BigEndian.PutUint32(crcBytes[:], crc)

		var lenBytes [4]byte
		binary.BigEndian.PutUint32(lenBytes[:], uint32(len(raw)))

		if len(raw) <= udpFirstChunkData {
			plain := make([]byte, 0, 4+len(raw)+4)
			plain = append(plain, lenBytes[:]...)
			plain = append(plain, raw...)
			plain = append(plain, crcBytes[:]...)
			_, _ = conn.Write(encryptChunk(block, plain))
		} else {
			// Chunk 0: 4B len + first 1006B
			c0 := make([]byte, 0, 4+udpFirstChunkData)
			c0 = append(c0, lenBytes[:]...)
			c0 = append(c0, raw[:udpFirstChunkData]...)
			_, _ = conn.Write(encryptChunk(block, c0))
			time.Sleep(550 * time.Microsecond)

			rem := append(append([]byte{}, raw[udpFirstChunkData:]...), crcBytes[:]...)
			for off := 0; off < len(rem); off += udpNextChunkData {
				end := off + udpNextChunkData
				if end > len(rem) {
					end = len(rem)
				}
				_, _ = conn.Write(encryptChunk(block, rem[off:end]))
				time.Sleep(550 * time.Microsecond)
			}
		}
		tick++
	}
}

func main() {
	tcpAddr := flag.String("tcp", ":5558", "TCP control listen address")
	udpAddr := flag.String("udp", ":5556", "UDP frame listen address")
	httpAddr := flag.String("http", ":8080", "Local browser viewer address")
	sendMirror := flag.Bool("send-mirror-on", false, "Send MIRRORING_STATE active frame on TCP connect")
	selfTest := flag.Bool("selftest", false, "Stream encrypted local test frames into UDP 5556")
	flag.Parse()

	block, err := aes.NewCipher([]byte(aesKeyString))
	if err != nil {
		log.Fatalf("AES init failed: %v", err)
	}

	hub := NewFrameHub()
	go runUDPReceiver(*udpAddr, block, hub)
	go runTCPControlServer(*tcpAddr, hub, *sendMirror)
	if *selfTest {
		go runSelfTest("127.0.0.1:5556", block)
	}

	http.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		_, _ = io.WriteString(w, indexHTML)
	})

	http.HandleFunc("/stats", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(hub.Snapshot())
	})

	http.HandleFunc("/stream", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "multipart/x-mixed-replace; boundary=frame")
		w.Header().Set("Cache-Control", "no-store")
		flusher, ok := w.(http.Flusher)
		if !ok {
			http.Error(w, "streaming unsupported", http.StatusInternalServerError)
			return
		}

		ch, initial := hub.Subscribe()
		defer hub.Unsubscribe(ch)

		writeFrame := func(jpg []byte) bool {
			_, err := fmt.Fprintf(w, "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: %d\r\n\r\n", len(jpg))
			if err != nil {
				return false
			}
			if _, err = w.Write(jpg); err != nil {
				return false
			}
			if _, err = io.WriteString(w, "\r\n"); err != nil {
				return false
			}
			flusher.Flush()
			return true
		}

		if len(initial) > 0 && !writeFrame(initial) {
			return
		}

		for {
			select {
			case <-r.Context().Done():
				return
			case jpg, ok := <-ch:
				if !ok || !writeFrame(jpg) {
					return
				}
			}
		}
	})

	log.Printf("[HTTP] NS400Z TFT Mock Viewer ready at http://localhost%s", *httpAddr)
	log.Fatal(http.ListenAndServe(*httpAddr, nil))
}

const indexHTML = `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<title>NS400Z TFT Mock Cluster (800×480)</title>
<style>
  body { background:#0b0e14; color:#e6edf3; font-family:system-ui,sans-serif; display:flex; flex-direction:column; align-items:center; padding:20px; margin:0; }
  h2 { margin:0 0 12px; font-weight:600; letter-spacing:.5px; }
  .controls { display:flex; gap:14px; margin-bottom:14px; align-items:center; font-size:14px; }
  .stage { position:relative; width:800px; height:480px; background:#000; border:2px solid #2d3748; border-radius:8px; overflow:hidden; box-shadow:0 12px 36px rgba(0,0,0,.6); }
  .stage img { width:800px; height:480px; display:block; object-fit:fill; }
  .overlay { position:absolute; inset:0; pointer-events:none; }
  .hidden { display:none; }
  .stats { width:800px; margin-top:14px; display:grid; grid-template-columns:repeat(4,1fr); gap:10px; }
  .card { background:#161b22; border:1px solid #30363d; border-radius:6px; padding:10px 12px; }
  .label { font-size:11px; color:#8b949e; text-transform:uppercase; }
  .val { font-size:18px; font-weight:600; margin-top:2px; font-variant-numeric:tabular-nums; }
  .warn { color:#f85149; }
  .ok { color:#3fb950; }
  .tcpbox { width:800px; margin-top:10px; background:#161b22; border:1px solid #30363d; border-radius:6px; padding:8px 12px; font-family:monospace; font-size:12px; color:#8b949e; word-break:break-all; }
</style>
</head>
<body>
  <h2>Bajaj Pulsar NS400Z — Mock TFT Cluster (800×480)</h2>
  <div class="controls">
    <label><input type="checkbox" id="toggleShroud" checked> Show OEM Shroud Overlay</label>
    <label><input type="checkbox" id="toggleSafe" checked> Show Safe Viewport Guides</label>
  </div>

  <div class="stage">
    <img src="/stream" alt="Waiting for UDP 5556 stream...">
    <!-- OEM occluded regions from TftWifiProtocol.kt -->
    <svg id="shroudSvg" class="overlay" viewBox="0 0 800 480">
      <rect x="0" y="0" width="800" height="64" fill="rgba(220,38,38,0.35)"/>
      <text x="12" y="38" fill="#fca5a5" font-size="13" font-family="monospace">OEM TOP STATUS + BLE TBT (y=0..64)</text>
      <rect x="0" y="64" width="34" height="416" fill="rgba(220,38,38,0.35)"/>
      <rect x="34" y="380" width="416" height="100" fill="rgba(220,38,38,0.35)"/>
      <text x="48" y="435" fill="#fca5a5" font-size="13" font-family="monospace">OEM ETD / TBT (y=380..480)</text>
      <rect x="450" y="278" width="350" height="202" fill="rgba(220,38,38,0.45)"/>
      <text x="485" y="385" fill="#fca5a5" font-size="15" font-family="monospace">OEM SPEEDO / FUEL (450..800, 278..480)</text>
    </svg>
    <svg id="safeSvg" class="overlay" viewBox="0 0 800 480">
      <rect x="34" y="66" width="414" height="254" fill="none" stroke="#22d3ee" stroke-width="2" stroke-dasharray="6 4"/>
      <text x="42" y="84" fill="#22d3ee" font-size="12" font-family="monospace">LEFT_COCKPIT 414×254</text>
      <rect x="34" y="66" width="750" height="208" fill="none" stroke="#a3e635" stroke-width="1.5" stroke-dasharray="4 4"/>
      <text x="580" y="84" fill="#a3e635" font-size="12" font-family="monospace">TOP_PANORAMA 750×208</text>
    </svg>
  </div>

  <div class="stats">
    <div class="card"><div class="label">FPS</div><div class="val" id="fps">0.0</div></div>
    <div class="card"><div class="label">Last JPEG Size</div><div class="val" id="size">0 B</div></div>
    <div class="card"><div class="label">Avg UDP Pace</div><div class="val" id="pace">0 µs</div></div>
    <div class="card"><div class="label">TCP 5558</div><div class="val" id="tcp">Idle</div></div>
    <div class="card"><div class="label">Frames OK</div><div class="val ok" id="ok">0</div></div>
    <div class="card"><div class="label">CRC32 Errors</div><div class="val" id="crc">0</div></div>
    <div class="card"><div class="label">Dropped / Partial</div><div class="val" id="drop">0</div></div>
    <div class="card"><div class="label">AES Decrypt Err</div><div class="val" id="dec">0</div></div>
  </div>
  <div class="tcpbox">Last TCP 5558 RX: <span id="tcphex">—</span></div>

<script>
  document.getElementById('toggleShroud').onchange = e =>
    document.getElementById('shroudSvg').classList.toggle('hidden', !e.target.checked);
  document.getElementById('toggleSafe').onchange = e =>
    document.getElementById('safeSvg').classList.toggle('hidden', !e.target.checked);

  async function poll() {
    try {
      const s = await (await fetch('/stats')).json();
      document.getElementById('fps').textContent = s.fps.toFixed(1);
      const sizeEl = document.getElementById('size');
      sizeEl.textContent = s.last_frame_bytes.toLocaleString() + ' B';
      sizeEl.className = 'val ' + (s.last_frame_bytes >= 26000 ? 'warn' : 'ok');
      document.getElementById('pace').textContent = s.avg_pace_us + ' µs';
      const tcpEl = document.getElementById('tcp');
      tcpEl.textContent = s.tcp_connected ? 'Connected' : 'Waiting';
      tcpEl.className = 'val ' + (s.tcp_connected ? 'ok' : '');
      document.getElementById('ok').textContent = s.frames_ok;
      document.getElementById('crc').textContent = s.crc_errors;
      document.getElementById('drop').textContent = s.frames_dropped;
      document.getElementById('dec').textContent = s.decrypt_errors;
      if (s.last_tcp_hex) document.getElementById('tcphex').textContent = s.last_tcp_hex;
    } catch (_) {}
  }
  setInterval(poll, 500);
  poll();
</script>
</body>
</html>`
