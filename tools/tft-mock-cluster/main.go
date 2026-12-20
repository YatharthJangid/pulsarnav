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
  * { box-sizing:border-box; }
  body { background:#0b0e14; color:#e6edf3; font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif; display:flex; flex-direction:column; align-items:center; padding:18px; margin:0; }
  h2 { margin:0 0 10px; font-weight:600; letter-spacing:.4px; font-size:19px; }
  .controls { display:flex; flex-wrap:wrap; gap:12px; margin-bottom:14px; align-items:center; justify-content:center; font-size:13px; color:#cbd5e1; }
  .controls label { display:inline-flex; align-items:center; gap:5px; cursor:pointer; user-select:none; }
  .controls input[type="range"] { width:105px; accent-color:#38bdf8; }
  .controls button { background:#1e293b; color:#e2e8f0; border:1px solid #334155; border-radius:6px; padding:4px 10px; font-size:12px; font-weight:600; cursor:pointer; }
  .controls button:hover { background:#334155; }

  /* Real NS400Z chamfered housing with side telltale LED bezels */
  .housing {
    display:flex;
    align-items:center;
    gap:0;
    padding:22px 18px 26px;
    background:linear-gradient(160deg,#1b1f26,#0b0d11 55%,#14171d);
    border:2px solid #2b313c;
    border-radius:36px 36px 28px 28px;
    clip-path:polygon(4% 0%,96% 0%,100% 10%,100% 90%,96% 100%,4% 100%,0% 90%,0% 10%);
    box-shadow:0 24px 60px rgba(0,0,0,.85), inset 0 2px 0 rgba(255,255,255,.07);
  }
  .telltale-rail {
    width:58px;
    height:480px;
    display:flex;
    flex-direction:column;
    justify-content:space-around;
    align-items:center;
    padding:52px 0;
  }
  .tt { opacity:0.22; transition:opacity .18s, filter .18s; }
  .tt.on { opacity:1; filter:drop-shadow(0 0 6px currentColor); }
  .tt-green { color:#22c55e; }
  .tt-blue { color:#3b82f6; }
  .tt-amber { color:#f59e0b; }

  .stage {
    position:relative;
    width:800px;
    height:480px;
    background:#000;
    border:2px solid #0f172a;
    border-radius:6px;
    overflow:hidden;
  }
  .stage img { width:800px; height:480px; display:block; object-fit:fill; }
  .overlay { position:absolute; inset:0; pointer-events:none; }
  .hidden { display:none; }
  .stats { width:952px; margin-top:14px; display:grid; grid-template-columns:repeat(4,1fr); gap:10px; }
  .card { background:#161b22; border:1px solid #30363d; border-radius:6px; padding:10px 12px; }
  .label { font-size:11px; color:#8b949e; text-transform:uppercase; }
  .val { font-size:18px; font-weight:600; margin-top:2px; font-variant-numeric:tabular-nums; }
  .warn { color:#f85149; }
  .ok { color:#3fb950; }
  .tcpbox { width:952px; margin-top:10px; background:#161b22; border:1px solid #30363d; border-radius:6px; padding:8px 12px; font-family:monospace; font-size:12px; color:#8b949e; word-break:break-all; }
</style>
</head>
<body>
  <h2>Bajaj Pulsar NS400Z — Authentic 5" TFT Mock Cluster (800×480)</h2>
  <div class="controls">
    <button id="btnView" type="button">View: Mirror Overlay</button>
    <label><input type="checkbox" id="toggleRealistic" checked> NS400Z Overlay</label>
    <label><input type="checkbox" id="toggleRawMask"> Raw Red Mask</label>
    <label><input type="checkbox" id="toggleSafe"> Safe Viewport Guides</label>
    <label><input type="checkbox" id="toggleDemo" checked> Demo Telemetry</label>
    <label>Speed <input type="range" id="speedSlider" min="0" max="155" value="68"></label>
    <button id="btnMode" type="button">Mode: Road</button>
  </div>

  <div class="housing">
    <!-- Left Hardware Telltale Bezel -->
    <div class="telltale-rail">
      <!-- Left Turn Signal -->
      <svg id="ttLeftTurn" class="tt tt-green on" width="28" height="28" viewBox="0 0 24 24" fill="currentColor">
        <path d="M12 4L3 12l9 8v-5h9V9h-9V4z"/>
      </svg>
      <!-- Low Beam / DRL -->
      <svg class="tt tt-green on" width="28" height="28" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round">
        <path d="M10 6c-3 0-5 2.7-5 6s2 6 5 6h2V6h-2z"/>
        <path d="M15 8l5-1M15 12l5 0M15 16l5 1"/>
      </svg>
    </div>

    <div class="stage">
      <img src="/stream" alt="Waiting for UDP 5556 stream...">

      <!-- Real NS400Z Mirror-Mode OEM Overlay (preserves open map/media area) -->
      <svg id="mirrorSvg" class="overlay" viewBox="0 0 800 480">
        <defs>
          <linearGradient id="nsTopGrad" x1="0" y1="0" x2="0" y2="1">
            <stop offset="0%" stop-color="rgba(4,9,18,0.96)"/>
            <stop offset="100%" stop-color="rgba(7,15,28,0.88)"/>
          </linearGradient>
          <linearGradient id="nsBlueGlow" x1="0" y1="0" x2="0.8" y2="1">
            <stop offset="0%" stop-color="rgba(16,86,160,0.88)"/>
            <stop offset="55%" stop-color="rgba(7,26,56,0.95)"/>
            <stop offset="100%" stop-color="rgba(3,7,14,0.98)"/>
          </linearGradient>
          <linearGradient id="nsBottomGrad" x1="0" y1="0" x2="0" y2="1">
            <stop offset="0%" stop-color="rgba(4,10,20,0.88)"/>
            <stop offset="100%" stop-color="rgba(2,5,10,0.98)"/>
          </linearGradient>
        </defs>

        <!-- TOP STATUS STRIP (y=0..64) matching real NS400Z photo -->
        <rect x="0" y="0" width="800" height="64" fill="url(#nsTopGrad)"/>
        <line x1="0" y1="64" x2="800" y2="64" stroke="rgba(125,211,252,0.22)" stroke-width="1"/>

        <!-- Ride Mode (/|\ Road) -->
        <g transform="translate(22,20)">
          <path d="M2 18 L9 4 M20 18 L13 4 M11 4 V9 M11 12 V17" fill="none" stroke="#e2e8f0" stroke-width="1.8" stroke-linecap="round"/>
          <text id="mModeText" x="30" y="16" fill="#f8fafc" font-size="20" font-weight="500">Road</text>
        </g>

        <!-- Center Yellow ABS / TC / MTC OFF -->
        <g transform="translate(260,18)" font-family="sans-serif">
          <circle cx="14" cy="14" r="12" fill="none" stroke="#eab308" stroke-width="1.8"/>
          <text x="14" y="18" text-anchor="middle" fill="#eab308" font-size="9" font-weight="800">TC</text>
          <circle cx="52" cy="14" r="12" fill="none" stroke="#eab308" stroke-width="1.8"/>
          <text x="52" y="18" text-anchor="middle" fill="#eab308" font-size="8" font-weight="800">ABS</text>
          <text x="78" y="19" fill="#e2e8f0" font-size="13" font-weight="600" letter-spacing="0.4">MTC OFF</text>
        </g>

        <!-- Right: BT + Warning Triangle + 12h Clock -->
        <g transform="translate(595,18)">
          <path d="M0 4 L9 13 L0 22 M4.5 4 V22 M4.5 4 L10 8.5 L0 17.5" fill="none" stroke="#e2e8f0" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round"/>
          <path d="M32 5 L42 22 L22 22 Z" fill="none" stroke="#ef4444" stroke-width="1.8" stroke-linejoin="round"/>
          <line x1="32" y1="11" x2="32" y2="16" stroke="#ef4444" stroke-width="1.8" stroke-linecap="round"/>
          <circle cx="32" cy="19.3" r="1" fill="#ef4444"/>
          <text id="mClock" x="180" y="20" text-anchor="end" fill="#f8fafc" font-size="21" font-weight="500" font-family="monospace">09:29pm</text>
        </g>

        <!-- LEFT EDGE TAB RAIL (x=0..34) with tiny '>' chevron -->
        <rect x="0" y="64" width="34" height="416" fill="rgba(4,9,18,0.88)"/>
        <path d="M12 315 L20 323 L12 331" fill="none" stroke="#cbd5e1" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"/>

        <!-- BOTTOM-LEFT ODO / Trip A / ETD BAR (x=34..450, y=380..480) -->
        <rect x="34" y="380" width="416" height="100" fill="url(#nsBottomGrad)"/>
        <line x1="34" y1="380" x2="450" y2="380" stroke="rgba(125,211,252,0.18)" stroke-width="1"/>
        <text x="50" y="418" fill="#38bdf8" font-size="13" font-weight="600">250 m · Turn left · Ring Rd</text>
        <text x="50" y="440" fill="#94a3b8" font-size="12" font-family="monospace">ETA 18 min · 11.4 km</text>
        <text x="50" y="468" fill="#e2e8f0" font-size="14" font-family="monospace">ODO 000008 km  |  Trip A 7.8 km</text>

        <!-- BOTTOM-RIGHT COMPACT NS400Z SPEED / GEAR / RPM / FUEL SHROUD (x=450..800, y=278..480) -->
        <path d="M450 326 L486 278 L800 278 L800 480 L450 480 Z" fill="url(#nsBlueGlow)" stroke="#38bdf8" stroke-width="1.6"/>
        <!-- Mini angled blue hockey-stick RPM bar -->
        <g id="mRpmBars"></g>
        <text x="782" y="314" text-anchor="end" fill="#bae6fd" font-size="10" font-family="monospace">RPM ×1000</text>
        <!-- Gear left + Speed center-right matching NS400Z typography -->
        <text id="mGear" x="498" y="400" text-anchor="middle" fill="#f8fafc" font-size="52" font-weight="600">1</text>
        <text x="498" y="418" text-anchor="middle" fill="#94a3b8" font-size="10" font-weight="600" letter-spacing="1">GEAR</text>
        <text id="mSpeed" x="646" y="406" text-anchor="middle" fill="#ffffff" font-size="84" font-weight="600" font-family="monospace">0</text>
        <text x="646" y="426" text-anchor="middle" fill="#cbd5e1" font-size="13">km/h</text>
        <!-- IFE indicator -->
        <path d="M744 398 H764 M759 393 L765 398 L759 403" fill="none" stroke="#ef4444" stroke-width="2.4" stroke-linecap="round"/>
        <text x="754" y="416" text-anchor="middle" fill="#cbd5e1" font-size="11">IFE</text>
        <!-- Fuel E [████__] F -->
        <g transform="translate(500,446)">
          <text x="0" y="15" fill="#cbd5e1" font-size="14" font-weight="700">E</text>
          <rect x="16" y="6" width="234" height="10" rx="2" fill="rgba(255,255,255,0.12)" stroke="#64748b" stroke-width="1"/>
          <rect x="18" y="8" width="28" height="6" fill="#d97706"/>
          <rect x="50" y="8" width="90" height="6" fill="#f8fafc"/>
          <text x="264" y="15" fill="#cbd5e1" font-size="14" font-weight="700">F</text>
        </g>
      </svg>

      <!-- Full Authentic NS400Z Ride Cluster (1:1 match to your photo) -->
      <svg id="fullClusterSvg" class="overlay hidden" viewBox="0 0 800 480">
        <defs>
          <radialGradient id="nsBgGlow" cx="56%" cy="54%" r="60%">
            <stop offset="0%" stop-color="#0d5fa8"/>
            <stop offset="45%" stop-color="#072a52"/>
            <stop offset="100%" stop-color="#02060d"/>
          </radialGradient>
        </defs>
        <rect x="0" y="0" width="800" height="480" fill="#03070f"/>
        <!-- Diagonal blue tachometer field glow -->
        <path d="M180 415 L258 395 L370 142 L725 142 L725 415 Z" fill="url(#nsBgGlow)" opacity="0.88"/>

        <!-- Top status bar -->
        <g transform="translate(26,34)">
          <path d="M2 16 L9 2 M20 16 L13 2 M11 2 V7 M11 10 V15" fill="none" stroke="#e2e8f0" stroke-width="1.8" stroke-linecap="round"/>
          <text id="fModeText" x="32" y="14" fill="#f8fafc" font-size="22" font-weight="500">Road</text>
        </g>
        <g transform="translate(260,32)">
          <circle cx="14" cy="14" r="13" fill="none" stroke="#eab308" stroke-width="2"/>
          <text x="14" y="18" text-anchor="middle" fill="#eab308" font-size="9" font-weight="800">TC</text>
          <circle cx="52" cy="14" r="13" fill="none" stroke="#eab308" stroke-width="2"/>
          <text x="52" y="18" text-anchor="middle" fill="#eab308" font-size="8" font-weight="800">ABS</text>
          <text x="78" y="19" fill="#e2e8f0" font-size="14" font-weight="600">MTC OFF</text>
        </g>
        <g transform="translate(595,30)">
          <path d="M0 4 L9 13 L0 22 M4.5 4 V22 M4.5 4 L10 8.5 L0 17.5" fill="none" stroke="#e2e8f0" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/>
          <path d="M32 5 L42 22 L22 22 Z" fill="none" stroke="#ef4444" stroke-width="1.8" stroke-linejoin="round"/>
          <line x1="32" y1="11" x2="32" y2="16" stroke="#ef4444" stroke-width="1.8"/>
          <circle cx="32" cy="19.3" r="1" fill="#ef4444"/>
          <text id="fClock" x="176" y="20" text-anchor="end" fill="#f8fafc" font-size="22" font-weight="500" font-family="monospace">09:29pm</text>
        </g>

        <!-- Hockey-stick RPM curve guide -->
        <path d="M178 408 L266 408 L382 142 L716 142" fill="none" stroke="rgba(186,230,253,0.75)" stroke-width="3"/>
        <path d="M555 142 L716 142" fill="none" stroke="#dc2626" stroke-width="10" opacity="0.88"/>
        <g id="fRpmBars"></g>
        <!-- RPM numeric labels along curve -->
        <g fill="#e2e8f0" font-size="13" font-family="monospace" font-weight="600">
          <text x="278" y="400">0</text>
          <text x="297" y="362">1</text>
          <text x="315" y="322">2</text>
          <text x="334" y="280">3</text>
          <text x="353" y="238">4</text>
          <text x="372" y="196">5</text>
          <text x="415" y="170">6</text>
          <text x="466" y="170">7</text>
          <text x="518" y="170">8</text>
          <text x="568" y="170">9</text>
          <text x="615" y="170">10</text>
          <text x="660" y="170">11</text>
          <text x="702" y="170">12</text>
        </g>
        <text x="716" y="186" text-anchor="end" fill="#cbd5e1" font-size="11" font-family="monospace">RPM ×1000</text>

        <!-- Big Gear Left & Big Speed Right -->
        <text id="fGear" x="130" y="322" text-anchor="middle" fill="#ffffff" font-size="108" font-weight="500">1</text>
        <text id="fSpeed" x="526" y="318" text-anchor="middle" fill="#ffffff" font-size="128" font-weight="500" font-family="monospace">0</text>
        <text x="526" y="352" text-anchor="middle" fill="#cbd5e1" font-size="19">km/h</text>

        <!-- Red IFE Arrow Right -->
        <path d="M726 322 H754 M746 312 L758 322 L746 332" fill="none" stroke="#ef4444" stroke-width="3.6" stroke-linecap="round"/>
        <text x="742" y="356" text-anchor="middle" fill="#e2e8f0" font-size="15">IFE</text>

        <!-- Tiny '>' Left Rail Chevron -->
        <path d="M18 394 L27 402 L18 410" fill="none" stroke="#cbd5e1" stroke-width="2" stroke-linecap="round"/>

        <!-- Bottom ODO / Trip A & Horizontal Fuel Gauge -->
        <text x="38" y="458" fill="#e2e8f0" font-size="18" font-family="monospace">ODO 000008 km | Trip A 7.8 km</text>
        <g transform="translate(476,416)">
          <text x="0" y="18" fill="#f8fafc" font-size="19" font-weight="600">E</text>
          <rect x="20" y="8" width="248" height="12" rx="2" fill="rgba(255,255,255,0.12)" stroke="#64748b" stroke-width="1"/>
          <rect x="23" y="11" width="32" height="6" fill="#d97706"/>
          <rect x="60" y="11" width="96" height="6" fill="#f8fafc"/>
          <text x="282" y="18" fill="#f8fafc" font-size="19" font-weight="600">F</text>
        </g>
      </svg>

      <!-- Optional Raw Red Occlusion Mask -->
      <svg id="rawMaskSvg" class="overlay hidden" viewBox="0 0 800 480">
        <rect x="0" y="0" width="800" height="64" fill="rgba(220,38,38,0.35)"/>
        <text x="12" y="38" fill="#fca5a5" font-size="13" font-family="monospace">OEM TOP STATUS + BLE TBT (y=0..64)</text>
        <rect x="0" y="64" width="34" height="416" fill="rgba(220,38,38,0.35)"/>
        <rect x="34" y="380" width="416" height="100" fill="rgba(220,38,38,0.35)"/>
        <text x="48" y="435" fill="#fca5a5" font-size="13" font-family="monospace">OEM ETD / TBT (y=380..480)</text>
        <rect x="450" y="278" width="350" height="202" fill="rgba(220,38,38,0.45)"/>
        <text x="485" y="385" fill="#fca5a5" font-size="15" font-family="monospace">OEM SPEEDO / FUEL (450..800, 278..480)</text>
      </svg>

      <!-- Optional Safe Viewport Guides -->
      <svg id="safeSvg" class="overlay hidden" viewBox="0 0 800 480">
        <rect x="34" y="66" width="414" height="254" fill="none" stroke="#22d3ee" stroke-width="2" stroke-dasharray="6 4"/>
        <text x="42" y="84" fill="#22d3ee" font-size="12" font-family="monospace">LEFT_COCKPIT 414×254</text>
        <rect x="34" y="66" width="750" height="208" fill="none" stroke="#a3e635" stroke-width="1.5" stroke-dasharray="4 4"/>
        <text x="580" y="84" fill="#a3e635" font-size="12" font-family="monospace">TOP_PANORAMA 750×208</text>
      </svg>
    </div>

    <!-- Right Hardware Telltale Bezel -->
    <div class="telltale-rail">
      <!-- Right Turn Signal -->
      <svg id="ttRightTurn" class="tt tt-green" width="28" height="28" viewBox="0 0 24 24" fill="currentColor">
        <path d="M12 4l9 8-9 8v-5H3V9h9V4z"/>
      </svg>
      <!-- High Beam -->
      <svg class="tt tt-blue on" width="28" height="28" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round">
        <path d="M14 6c3 0 5 2.7 5 6s-2 6-5 6h-2V6h2z"/>
        <path d="M9 8H4M9 12H4M9 16H4"/>
      </svg>
      <!-- Check Engine -->
      <svg class="tt tt-amber on" width="28" height="28" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linejoin="round">
        <path d="M6 10h2l2-3h5l1 3h2v4l2 1v4h-3l-2 2H9l-2-2H5v-4l1-1v-4z"/>
        <path d="M10 4h4"/>
      </svg>
    </div>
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
  const SVG_NS = 'http://www.w3.org/2000/svg';
  const MODES = ['Road', 'Sport', 'Rain', 'Off-Road'];
  let modeIdx = 0;
  let fullClusterView = false;

  // Mini angled RPM bars (mirror mode)
  const mRpmGroup = document.getElementById('mRpmBars');
  const mRpmEls = [];
  for (let i = 0; i < 20; i++) {
    const r = document.createElementNS(SVG_NS, 'rect');
    r.setAttribute('x', String(496 + i * 14.2));
    r.setAttribute('y', '286');
    r.setAttribute('width', '11');
    r.setAttribute('height', '11');
    r.setAttribute('rx', '2');
    r.setAttribute('fill', 'rgba(148,163,184,0.18)');
    mRpmGroup.appendChild(r);
    mRpmEls.push(r);
  }

  // Full authentic hockey-stick RPM bars (full cluster view)
  const fRpmGroup = document.getElementById('fRpmBars');
  const fRpmEls = [];
  for (let i = 0; i < 24; i++) {
    const r = document.createElementNS(SVG_NS, 'rect');
    if (i < 10) {
      const p = i / 10;
      const x = 250 + p * 120;
      const y = 398 - p * 252;
      r.setAttribute('x', String(x));
      r.setAttribute('y', String(y));
      r.setAttribute('width', '16');
      r.setAttribute('height', '14');
      r.setAttribute('transform', 'rotate(-65 ' + x + ' ' + y + ')');
    } else {
      const j = i - 10;
      r.setAttribute('x', String(392 + j * 23));
      r.setAttribute('y', '128');
      r.setAttribute('width', '19');
      r.setAttribute('height', '12');
    }
    r.setAttribute('rx', '1.5');
    r.setAttribute('fill', 'rgba(148,163,184,0.16)');
    fRpmGroup.appendChild(r);
    fRpmEls.push(r);
  }

  function speedToGearAndRpm(speed) {
    if (speed <= 1) return { gear: 'N', rpm: 1450 };
    if (speed < 22) return { gear: '1', rpm: 2400 + speed * 310 };
    if (speed < 44) return { gear: '2', rpm: 3200 + (speed - 22) * 280 };
    if (speed < 66) return { gear: '3', rpm: 3900 + (speed - 44) * 250 };
    if (speed < 92) return { gear: '4', rpm: 4400 + (speed - 66) * 220 };
    if (speed < 120) return { gear: '5', rpm: 4900 + (speed - 92) * 190 };
    return { gear: '6', rpm: Math.min(11800, 5600 + (speed - 120) * 165) };
  }

  function format12hClock(d) {
    let h = d.getHours();
    const ampm = h >= 12 ? 'pm' : 'am';
    h = h % 12 || 12;
    return String(h).padStart(2, '0') + ':' + String(d.getMinutes()).padStart(2, '0') + ampm;
  }

  function renderCluster(speed) {
    const s = Math.round(Math.max(0, Math.min(155, speed)));
    const { gear, rpm } = speedToGearAndRpm(s);
    const clk = format12hClock(new Date());

    document.getElementById('mSpeed').textContent = String(s);
    document.getElementById('fSpeed').textContent = String(s);
    document.getElementById('mGear').textContent = gear;
    document.getElementById('fGear').textContent = gear;
    document.getElementById('mGear').setAttribute('fill', gear === 'N' ? '#22c55e' : '#f8fafc');
    document.getElementById('fGear').setAttribute('fill', gear === 'N' ? '#22c55e' : '#ffffff');
    document.getElementById('mClock').textContent = clk;
    document.getElementById('fClock').textContent = clk;

    const mActive = Math.round((rpm / 12000) * mRpmEls.length);
    for (let i = 0; i < mRpmEls.length; i++) {
      let c = 'rgba(148,163,184,0.18)';
      if (i < mActive) c = i >= 15 ? '#ef4444' : '#7dd3fc';
      mRpmEls[i].setAttribute('fill', c);
    }
    const fActive = Math.round((rpm / 12000) * fRpmEls.length);
    for (let i = 0; i < fRpmEls.length; i++) {
      let c = 'rgba(148,163,184,0.16)';
      if (i < fActive) c = i >= 18 ? '#ef4444' : '#f8fafc';
      fRpmEls[i].setAttribute('fill', c);
    }
  }

  function applyOverlayVisibility() {
    const showReal = document.getElementById('toggleRealistic').checked;
    document.getElementById('mirrorSvg').classList.toggle('hidden', !showReal || fullClusterView);
    document.getElementById('fullClusterSvg').classList.toggle('hidden', !showReal || !fullClusterView);
  }

  document.getElementById('btnView').onclick = () => {
    fullClusterView = !fullClusterView;
    document.getElementById('btnView').textContent = fullClusterView ? 'View: Full Cluster (Photo)' : 'View: Mirror Overlay';
    applyOverlayVisibility();
  };
  document.getElementById('toggleRealistic').onchange = applyOverlayVisibility;
  document.getElementById('toggleRawMask').onchange = e =>
    document.getElementById('rawMaskSvg').classList.toggle('hidden', !e.target.checked);
  document.getElementById('toggleSafe').onchange = e =>
    document.getElementById('safeSvg').classList.toggle('hidden', !e.target.checked);

  document.getElementById('btnMode').onclick = () => {
    modeIdx = (modeIdx + 1) % MODES.length;
    const name = MODES[modeIdx];
    document.getElementById('btnMode').textContent = 'Mode: ' + name;
    document.getElementById('mModeText').textContent = name;
    document.getElementById('fModeText').textContent = name;
  };

  const slider = document.getElementById('speedSlider');
  const demoToggle = document.getElementById('toggleDemo');
  slider.oninput = () => {
    demoToggle.checked = false;
    renderCluster(Number(slider.value));
  };

  let t = 0;
  let blink = 0;
  setInterval(() => {
    if (demoToggle.checked) {
      t += 0.08;
      const spd = 62 + 54 * Math.sin(t) + 12 * Math.sin(t * 2.3);
      slider.value = String(Math.round(Math.max(0, Math.min(155, spd))));
    }
    blink++;
    if (blink % 5 === 0) {
      document.getElementById('ttLeftTurn').classList.toggle('on');
    }
    renderCluster(Number(slider.value));
  }, 120);
  renderCluster(Number(slider.value));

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
