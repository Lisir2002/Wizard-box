// Wizard MagicBox QEMU Phase 0 Guest Agent（原型）。
//
// 只实现 Phase 0 验证所需的最小 WAG1 帧协议：HELLO/HELLO_ACK、PING/PONG、
// agent.hello、exec.run（返回内联输出）与 :8080/phase0 状态页。
// 正式实现会按 docs/qemu-vm-interfaces.md 补全流式 exec/PTY/Job。
package main

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"
)

const (
	magic       = "WAG1"
	protoVer    = 1
	typeHello   = 1
	typeHelloA  = 2
	typeRequest = 3
	typeResp    = 4
	typePing    = 8
	typePong    = 9
	maxControl  = 1 << 20
)

type header struct {
	Magic      [4]byte
	Version    uint8
	Type       uint8
	Flags      uint16
	RequestID  uint32
	StreamID   uint32
	Seq        uint32
	PayloadLen uint32
}

type agentInfo struct {
	AgentVersion      string   `json:"agentVersion"`
	Protocol          int      `json:"protocol"`
	Capabilities      []string `json:"capabilities"`
	BootID            string   `json:"bootId"`
	ImageVersion      string   `json:"imageVersion"`
	DataFormatVersion int      `json:"dataFormatVersion"`
	WorkspaceMounted  bool     `json:"workspaceMounted"`
	DataMounted       bool     `json:"dataMounted"`
	Hostname          string   `json:"hostname"`
	Kernel            string   `json:"kernel"`
	UptimeSec         string   `json:"uptimeSec"`
}

func readHeader(r io.Reader) (header, error) {
	var b [24]byte
	if _, err := io.ReadFull(r, b[:]); err != nil {
		return header{}, err
	}
	var h header
	copy(h.Magic[:], b[0:4])
	h.Version = b[4]
	h.Type = b[5]
	h.Flags = binary.BigEndian.Uint16(b[6:8])
	h.RequestID = binary.BigEndian.Uint32(b[8:12])
	h.StreamID = binary.BigEndian.Uint32(b[12:16])
	h.Seq = binary.BigEndian.Uint32(b[16:20])
	h.PayloadLen = binary.BigEndian.Uint32(b[20:24])
	if string(h.Magic[:]) != magic {
		return h, fmt.Errorf("bad magic %q", h.Magic[:])
	}
	if h.Version != protoVer {
		return h, fmt.Errorf("unsupported version %d", h.Version)
	}
	if h.PayloadLen > maxControl {
		return h, fmt.Errorf("payload too large: %d", h.PayloadLen)
	}
	return h, nil
}

func writeFrame(w io.Writer, typ uint8, reqID uint32, payload []byte) error {
	var b [24]byte
	copy(b[0:4], []byte(magic))
	b[4] = protoVer
	b[5] = typ
	binary.BigEndian.PutUint16(b[6:8], 0)
	binary.BigEndian.PutUint32(b[8:12], reqID)
	binary.BigEndian.PutUint32(b[12:16], 0)
	binary.BigEndian.PutUint32(b[16:20], 0)
	binary.BigEndian.PutUint32(b[20:24], uint32(len(payload)))
	if _, err := w.Write(b[:]); err != nil {
		return err
	}
	if len(payload) > 0 {
		if _, err := w.Write(payload); err != nil {
			return err
		}
	}
	return nil
}

func readTrimmed(path string) string {
	b, err := os.ReadFile(path)
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(b))
}

func collectInfo() agentInfo {
	a := agentInfo{
		AgentVersion:      "phase0",
		Protocol:          1,
		Capabilities:      []string{"hello", "ping", "agent.hello", "exec.run", "http.status"},
		BootID:            readTrimmed("/proc/sys/kernel/random/boot_id"),
		ImageVersion:      "phase0",
		DataFormatVersion: 1,
	}
	if b, err := os.ReadFile("/etc/wizard-vm-release"); err == nil {
		for _, line := range strings.Split(string(b), "\n") {
			if strings.HasPrefix(line, "image=") {
				a.ImageVersion = strings.TrimSpace(strings.TrimPrefix(line, "image="))
			}
		}
	}
	if _, err := os.Stat("/mnt/host/phase0-share.txt"); err == nil {
		a.WorkspaceMounted = true
	}
	if _, err := os.Stat("/data/.wmb-data"); err == nil {
		a.DataMounted = true
	}
	if hn, err := os.Hostname(); err == nil {
		a.Hostname = hn
	}
	k := readTrimmed("/proc/version")
	if len(k) > 160 {
		k = k[:160]
	}
	a.Kernel = k
	a.UptimeSec = readTrimmed("/proc/uptime")
	return a
}

func mustJSON(v any) []byte {
	b, err := json.Marshal(v)
	if err != nil {
		return []byte(`{"ok":false,"error":"marshal failed"}`)
	}
	return b
}

type rpcRequest struct {
	Method string          `json:"method"`
	Params json.RawMessage `json:"params"`
}

type execParams struct {
	Argv    []string `json:"argv"`
	Timeout int      `json:"timeoutMs"`
}

func handleRequest(reqID uint32, payload []byte) []byte {
	var req rpcRequest
	if err := json.Unmarshal(payload, &req); err != nil {
		return mustJSON(map[string]any{"ok": false, "error": map[string]any{"code": "INVALID_JSON", "message": err.Error()}})
	}
	switch req.Method {
	case "agent.hello":
		return mustJSON(map[string]any{"ok": true, "result": collectInfo()})
	case "ping":
		return mustJSON(map[string]any{"ok": true, "result": map[string]any{"pong": true, "nowMs": time.Now().UnixMilli()}})
	case "exec.run":
		var p execParams
		if err := json.Unmarshal(req.Params, &p); err != nil || len(p.Argv) == 0 {
			return mustJSON(map[string]any{"ok": false, "error": map[string]any{"code": "INVALID_PARAMS", "message": "argv required"}})
		}
		timeout := time.Duration(p.Timeout) * time.Millisecond
		if timeout <= 0 || timeout > 15000*time.Millisecond {
			timeout = 10 * time.Second
		}
		cmd := exec.Command(p.Argv[0], p.Argv[1:]...)
		var stdout, stderr bytes.Buffer
		cmd.Stdout = &stdout
		cmd.Stderr = &stderr
		if err := cmd.Start(); err != nil {
			return mustJSON(map[string]any{"ok": false, "error": map[string]any{"code": "EXEC_FAILED", "message": err.Error()}})
		}
		done := make(chan error, 1)
		go func() { done <- cmd.Wait() }()
		var waitErr error
		select {
		case waitErr = <-done:
		case <-time.After(timeout):
			_ = cmd.Process.Kill()
			<-done
			return mustJSON(map[string]any{"ok": false, "error": map[string]any{"code": "TIMEOUT", "message": "command timed out"}})
		}
		exitCode := 0
		if waitErr != nil {
			var ee *exec.ExitError
			if errors.As(waitErr, &ee) {
				exitCode = ee.ExitCode()
			} else {
				exitCode = -1
			}
		}
		return mustJSON(map[string]any{"ok": true, "result": map[string]any{
			"exitCode": exitCode, "stdout": stdout.String(), "stderr": stderr.String(),
		}})
	default:
		return mustJSON(map[string]any{"ok": false, "error": map[string]any{"code": "UNKNOWN_METHOD", "message": req.Method}})
	}
}

func findAgentPort(explicit string) string {
	if explicit != "" {
		return explicit
	}
	if _, err := os.Stat("/dev/virtio-ports/org.wizard.agent"); err == nil {
		return "/dev/virtio-ports/org.wizard.agent"
	}
	entries, _ := filepath.Glob("/sys/class/virtio-ports/*")
	for _, dir := range entries {
		name := readTrimmed(filepath.Join(dir, "name"))
		if name == "org.wizard.agent" {
			p := "/dev/" + filepath.Base(dir)
			if _, err := os.Stat(p); err == nil {
				return p
			}
		}
	}
	return ""
}

func serveHTTP(addr string) {
	mux := http.NewServeMux()
	mux.HandleFunc("/phase0", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(collectInfo())
	})
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.WriteString(w, "wmb-phase0\n")
	})
	go func() {
		fmt.Fprintf(os.Stderr, "wmb-agent: http %s\n", addr)
		ln, err := net.Listen("tcp4", addr)
		if err != nil {
			fmt.Fprintf(os.Stderr, "wmb-agent: http listen error: %v\n", err)
			return
		}
		if err := http.Serve(ln, mux); err != nil {
			fmt.Fprintf(os.Stderr, "wmb-agent: http error: %v\n", err)
		}
	}()
}

func logf(format string, args ...any) {
	fmt.Fprintf(os.Stderr, "wmb-agent: "+format+"\n", args...)
}

func main() {
	portFlag := flag.String("port", "", "virtio-serial port path")
	httpAddr := flag.String("http", ":8080", "phase0 status HTTP listen address (empty disables)")
	flag.Parse()

	if *httpAddr != "" {
		serveHTTP(*httpAddr)
	}
	for {
		port := findAgentPort(*portFlag)
		if port == "" {
			logf("waiting for virtio-serial port")
			time.Sleep(500 * time.Millisecond)
			continue
		}
		logf("opening %s", port)
		f, err := os.OpenFile(port, os.O_RDWR, 0)
		if err != nil {
			logf("open failed: %v", err)
			time.Sleep(500 * time.Millisecond)
			continue
		}
		logf("connected, waiting for frames")
		serve(f)
		_ = f.Close()
		logf("port closed, reconnecting")
		time.Sleep(500 * time.Millisecond)
	}
}

func serve(f *os.File) {
	for {
		h, err := readHeader(f)
		if err != nil {
			if err != io.EOF {
				logf("read header: %v", err)
			}
			return
		}
		payload := make([]byte, h.PayloadLen)
		if _, err := io.ReadFull(f, payload); err != nil {
			logf("read payload: %v", err)
			return
		}
		var outType uint8
		var outPayload []byte
		switch h.Type {
		case typeHello:
			outType = typeHelloA
			outPayload = mustJSON(collectInfo())
		case typePing:
			outType = typePong
			outPayload = payload
		case typeRequest:
			outType = typeResp
			outPayload = handleRequest(h.RequestID, payload)
		default:
			logf("ignoring frame type %d", h.Type)
			continue
		}
		if err := writeFrame(f, outType, h.RequestID, outPayload); err != nil {
			logf("write response: %v", err)
			return
		}
	}
}
