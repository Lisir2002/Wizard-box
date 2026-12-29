// Wizard MagicBox QEMU Guest Agent（Phase 1 正式版）。
//
// 运行在 VM 内 root 身份，监听 virtio-serial 字符设备 org.wizard.agent，
// 实现 docs/qemu-vm-interfaces.md 的 WAG1 帧协议与会话/任务/文件/探测 RPC。
// 兼容 Phase 0 的 exec.run、agent.hello 与 HTTP /phase0 状态页。
package main

import (
	"bufio"
	"bytes"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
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
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
	"unsafe"
)

const (
	maxConcurrentRequests = 64
	maxRelayConnections   = 128
	magic                 = "WAG1"
	protoVer              = 1
	typeHello             = 1
	typeHelloAck          = 2
	typeRequest           = 3
	typeResponse          = 4
	typeStreamData        = 5
	typeStreamEnd         = 6
	typeEvent             = 7
	typePing              = 8
	typePong              = 9
	flagStdin             = 0x0001
	maxControlPayload     = 1 << 20
	maxStreamPayload      = 64 * 1024
	ringSize              = 256 * 1024
	agentVersion          = "phase1"
	imageVersion          = "phase1-1"
	defaultPathEnv        = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
	tiocGPTN              = 0x80045430
	tiocSPTLCK            = 0x40045431
	tiocSWINSZ            = 0x5414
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

var (
	connMu      sync.Mutex
	currentConn *os.File
	writeMu     sync.Mutex
)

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
	if h.PayloadLen > maxControlPayload {
		return h, fmt.Errorf("payload too large: %d", h.PayloadLen)
	}
	return h, nil
}

func writeFrameTo(w io.Writer, typ uint8, flags uint16, reqID, streamID, seq uint32, payload []byte) error {
	var b [24]byte
	copy(b[0:4], []byte(magic))
	b[4] = protoVer
	b[5] = typ
	binary.BigEndian.PutUint16(b[6:8], flags)
	binary.BigEndian.PutUint32(b[8:12], reqID)
	binary.BigEndian.PutUint32(b[12:16], streamID)
	binary.BigEndian.PutUint32(b[16:20], seq)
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

func sendFrame(typ uint8, flags uint16, reqID, streamID, seq uint32, payload []byte) error {
	connMu.Lock()
	f := currentConn
	if f == nil {
		connMu.Unlock()
		return errors.New("no active agent connection")
	}
	writeMu.Lock()
	err := writeFrameTo(f, typ, flags, reqID, streamID, seq, payload)
	writeMu.Unlock()
	connMu.Unlock()
	return err
}

func mustJSON(v any) []byte {
	b, err := json.Marshal(v)
	if err != nil {
		return []byte(`{"ok":false,"error":{"code":"INTERNAL","message":"marshal failed"}}`)
	}
	return b
}

func okResult(result any) []byte {
	return mustJSON(map[string]any{"ok": true, "result": result})
}

func errResult(code, message string) []byte {
	return mustJSON(map[string]any{"ok": false, "error": map[string]any{"code": code, "message": message}})
}

func readTrimmed(path string) string {
	b, err := os.ReadFile(path)
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(b))
}

func readImageVersion() string {
	b, err := os.ReadFile("/etc/wizard-vm-release")
	if err != nil {
		return imageVersion
	}
	for _, line := range strings.Split(string(b), "\n") {
		if strings.HasPrefix(line, "image=") {
			v := strings.TrimSpace(strings.TrimPrefix(line, "image="))
			if v != "" {
				return v
			}
		}
	}
	return imageVersion
}

func collectInfo() map[string]any {
	memTotal, memAvail := readMemInfo()
	return map[string]any{
		"agentVersion":         agentVersion,
		"protocol":             protoVer,
		"capabilities":         []string{"hello", "ping", "agent.hello", "agent.ping", "system.info", "system.syncClock", "system.shutdown", "exec.run", "exec.start", "exec.write", "exec.resize", "exec.signal", "job.list", "job.status", "job.wait", "job.attach", "fs.stat", "fs.list", "fs.read", "fs.write", "fs.rename", "fs.delete", "fs.mkdir", "service.list", "service.status", "service.action", "service.logs", "package.index", "package.query", "proc.list", "net.listen", "net.listeners", "net.relay", "net.relayStop", "net.relayList", "share.status", "share.remount", "http.status"},
		"bootId":               readTrimmed("/proc/sys/kernel/random/boot_id"),
		"imageVersion":         readImageVersion(),
		"dataFormatVersion":    1,
		"workspaceMounted":     workspaceMounted(),
		"dataMounted":          dataDiskMounted(),
		"hostname":             hostname(),
		"kernel":               kernelVersion(),
		"uptimeSec":            readTrimmed("/proc/uptime"),
		"uptimeMs":             readUptimeMs(),
		"memoryTotalBytes":     memTotal,
		"memoryAvailableBytes": memAvail,
		"internalTcpPorts":     internalTCPPorts(),
		"httpListenAddr":       currentHTTPAddr(),
	}
}

func hostname() string {
	h, err := os.Hostname()
	if err != nil {
		return ""
	}
	return h
}

func kernelVersion() string {
	k := readTrimmed("/proc/version")
	if len(k) > 200 {
		k = k[:200]
	}
	return k
}

func pathExists(p string) bool {
	_, err := os.Stat(p)
	return err == nil
}

// workspaceMounted 读取 init 写入的 /run/wmb-mounts：Phase 1 只有 root_bind=ok 才算工作区挂载成功；
// Phase 0 探针把共享目录直接作为 9p 根，存在 phase0-share.txt 即视为已挂载。
func dataDiskMounted() bool {
	b, err := os.ReadFile("/proc/mounts")
	if err != nil {
		return false
	}
	for _, line := range strings.Split(string(b), "\n") {
		fields := strings.Fields(line)
		if len(fields) >= 2 && fields[1] == "/data" {
			return true
		}
	}
	return false
}

func workspaceMounted() bool {
	if b, err := os.ReadFile("/run/wmb-mounts"); err == nil {
		if strings.Contains(string(b), "root_bind=ok") {
			return true
		}
	}
	return pathExists("/mnt/host/phase0-share.txt")
}

func readUptimeMs() int64 {
	fields := strings.Fields(readTrimmed("/proc/uptime"))
	if len(fields) == 0 {
		return 0
	}
	v, err := strconv.ParseFloat(fields[0], 64)
	if err != nil {
		return 0
	}
	return int64(v * 1000)
}

func readMemInfo() (total int64, available int64) {
	f, err := os.Open("/proc/meminfo")
	if err != nil {
		return 0, 0
	}
	defer f.Close()
	s := bufio.NewScanner(f)
	for s.Scan() {
		fields := strings.Fields(s.Text())
		if len(fields) < 2 {
			continue
		}
		v, _ := strconv.ParseInt(fields[1], 10, 64)
		switch fields[0] {
		case "MemTotal:":
			total = v * 1024
		case "MemAvailable:":
			available = v * 1024
		}
	}
	return total, available
}

// ---------- 环形缓冲 ----------

type ringBuf struct {
	mu      sync.Mutex
	max     int
	data    []byte
	written int64
}

func newRingBuf() *ringBuf { return &ringBuf{max: ringSize} }

func (r *ringBuf) Append(p []byte) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.data = append(r.data, p...)
	if len(r.data) > r.max {
		r.data = append([]byte(nil), r.data[len(r.data)-r.max:]...)
	}
	r.written += int64(len(p))
}

func (r *ringBuf) Tail() (data []byte, startSeq int64) {
	r.mu.Lock()
	defer r.mu.Unlock()
	cp := append([]byte(nil), r.data...)
	return cp, r.written - int64(len(r.data))
}

// ---------- Job 管理 ----------

type job struct {
	id          string
	workspaceID string
	argv        []string
	cwd         string
	tty         bool
	cols        int
	rows        int
	cmd         *exec.Cmd
	pid         int
	startedAtMs int64

	stdinID  uint32
	stdoutID uint32
	stderrID uint32
	seqMu    sync.Mutex
	seqs     map[uint32]uint32

	stdinMu    sync.Mutex
	stdin      io.WriteCloser
	master     *os.File
	streamIn   chan stdinEvent
	stdinEOF   chan struct{}
	eofOnce    sync.Once
	stdoutRing *ringBuf
	stderrRing *ringBuf

	mu       sync.Mutex
	done     chan struct{}
	exitCode *int
	timedOut bool
}

var (
	jobsMu    sync.Mutex
	jobs      = map[string]*job{}
	jobSeq    uint64
	streamSeq uint32
)

func allocStreamID() uint32 {
	streamSeq++
	return streamSeq
}

func findJob(id string) *job {
	jobsMu.Lock()
	defer jobsMu.Unlock()
	return jobs[id]
}

func (j *job) nextSeq(streamID uint32, n int) uint32 {
	j.seqMu.Lock()
	defer j.seqMu.Unlock()
	seq := j.seqs[streamID]
	j.seqs[streamID] = seq + uint32(n)
	return seq
}

// streamSink 实现 io.Writer，把输出同时写入环形缓冲与 WAG1 STREAM_DATA 帧。
type streamSink struct {
	j        *job
	streamID uint32
	ring     *ringBuf
}

func (s *streamSink) Write(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	if s.ring != nil {
		s.ring.Append(p)
	}
	offset := 0
	for offset < len(p) {
		n := len(p) - offset
		if n > maxStreamPayload {
			n = maxStreamPayload
		}
		chunk := p[offset : offset+n]
		seq := s.j.nextSeq(s.streamID, n)
		_ = sendFrame(typeStreamData, 0, 0, s.streamID, seq, chunk)
		offset += n
	}
	return len(p), nil
}

func (j *job) writeStdin(p []byte) error {
	j.stdinMu.Lock()
	defer j.stdinMu.Unlock()
	if j.master != nil {
		_, err := j.master.Write(p)
		return err
	}
	if j.stdin == nil {
		return errors.New("stdin closed")
	}
	_, err := j.stdin.Write(p)
	return err
}

func (j *job) closeStdin() {
	j.stdinMu.Lock()
	defer j.stdinMu.Unlock()
	if j.stdin != nil {
		_ = j.stdin.Close()
		j.stdin = nil
	}
}

func (j *job) signal(name string) error {
	sig := syscall.SIGTERM
	switch strings.ToUpper(strings.TrimPrefix(name, "SIG")) {
	case "TERM":
		sig = syscall.SIGTERM
	case "KILL":
		sig = syscall.SIGKILL
	case "INT":
		sig = syscall.SIGINT
	case "HUP":
		sig = syscall.SIGHUP
	case "QUIT":
		sig = syscall.SIGQUIT
	case "USR1":
		sig = syscall.SIGUSR1
	case "USR2":
		sig = syscall.SIGUSR2
	}
	if j.pid <= 0 {
		return errors.New("no pid")
	}
	// 命令以独立进程组启动，负 pid 发给整个组，覆盖 shell 派生的子孙进程。
	if err := syscall.Kill(-j.pid, sig); err != nil {
		return syscall.Kill(j.pid, sig)
	}
	return nil
}

type winsize struct {
	Row    uint16
	Col    uint16
	Xpixel uint16
	Ypixel uint16
}

func ioctlPtr(fd uintptr, req uintptr, arg unsafe.Pointer) error {
	_, _, errno := syscall.Syscall(syscall.SYS_IOCTL, fd, req, uintptr(arg))
	if errno != 0 {
		return errno
	}
	return nil
}

func resizePty(master *os.File, cols, rows int) error {
	if master == nil || cols <= 0 || rows <= 0 {
		return nil
	}
	ws := winsize{Row: uint16(rows), Col: uint16(cols)}
	return ioctlPtr(master.Fd(), tiocSWINSZ, unsafe.Pointer(&ws))
}

func (j *job) jobJSON() map[string]any {
	j.mu.Lock()
	defer j.mu.Unlock()
	state := "RUNNING"
	var exit any = nil
	if j.exitCode != nil {
		state = "EXITED"
		exit = *j.exitCode
	}
	return map[string]any{
		"jobId":       j.id,
		"workspaceId": j.workspaceID,
		"argv":        j.argv,
		"cwd":         j.cwd,
		"pid":         j.pid,
		"tty":         j.tty,
		"startedAtMs": j.startedAtMs,
		"state":       state,
		"exitCode":    exit,
	}
}

func finalizeJob(j *job, exitCode int) {
	j.mu.Lock()
	if j.exitCode != nil {
		j.mu.Unlock()
		return
	}
	j.exitCode = &exitCode
	close(j.done)
	j.mu.Unlock()

	_ = sendFrame(typeStreamEnd, 0, 0, j.stdoutID, 0, nil)
	if j.stderrID != 0 && j.stderrID != j.stdoutID {
		_ = sendFrame(typeStreamEnd, 0, 0, j.stderrID, 0, nil)
	}
	event := map[string]any{"type": "job.exit", "jobId": j.id, "exitCode": exitCode, "atMs": time.Now().UnixMilli()}
	_ = sendFrame(typeEvent, 0, 0, 0, 0, mustJSON(event))
}

type stdinEvent struct {
	data []byte
}

func (j *job) stdinLoop() {
	defer j.closeStdin()
	for {
		select {
		case ev, ok := <-j.streamIn:
			if !ok {
				return
			}
			if len(ev.data) > 0 {
				_ = j.writeStdin(ev.data)
			}
		case <-j.stdinEOF:
			// EOF 独立于有界数据队列，绝不会因队列满而丢失；
			// 先把已入队的数据写完，再关闭 stdin 传递半关闭。
			for {
				select {
				case ev := <-j.streamIn:
					if len(ev.data) > 0 {
						_ = j.writeStdin(ev.data)
					}
				default:
					return
				}
			}
		case <-j.done:
			return
		}
	}
}

type execStartParams struct {
	Argv        []string          `json:"argv"`
	Cwd         string            `json:"cwd"`
	WorkspaceID string            `json:"workspaceId"`
	Env         map[string]string `json:"env"`
	Tty         bool              `json:"tty"`
	Cols        int               `json:"cols"`
	Rows        int               `json:"rows"`
	TimeoutMs   int64             `json:"timeoutMs"`
}

func buildEnv(extra map[string]string) []string {
	merged := map[string]string{}
	for _, kv := range os.Environ() {
		if i := strings.IndexByte(kv, '='); i > 0 {
			merged[kv[:i]] = kv[i+1:]
		}
	}
	if merged["PATH"] == "" {
		merged["PATH"] = defaultPathEnv
	}
	if merged["HOME"] == "" {
		merged["HOME"] = "/root"
	}
	for k, v := range extra {
		merged[k] = v
	}
	out := make([]string, 0, len(merged))
	for k, v := range merged {
		out = append(out, k+"="+v)
	}
	sort.Strings(out)
	return out
}

func startJob(p execStartParams) (map[string]any, error) {
	if len(p.Argv) == 0 {
		return nil, errors.New("argv required")
	}
	cwd := p.Cwd
	if cwd == "" {
		cwd = "/root"
	}
	bin, err := exec.LookPath(p.Argv[0])
	if err != nil {
		return nil, fmt.Errorf("command not found: %s", p.Argv[0])
	}
	cmd := exec.Command(bin, p.Argv[1:]...)
	cmd.Dir = cwd
	env := buildEnv(p.Env)
	if p.Tty {
		env = append(env, "TERM=xterm-256color")
	}
	cmd.Env = env

	j := &job{
		id:          fmt.Sprintf("j_%d_%d", time.Now().UnixMilli(), atomic.AddUint64(&jobSeq, 1)),
		workspaceID: p.WorkspaceID,
		argv:        append([]string(nil), p.Argv...),
		cwd:         cwd,
		tty:         p.Tty,
		cols:        p.Cols,
		rows:        p.Rows,
		cmd:         cmd,
		startedAtMs: time.Now().UnixMilli(),
		seqs:        map[uint32]uint32{},
		streamIn:    make(chan stdinEvent, 256),
		stdinEOF:    make(chan struct{}),
		stdoutRing:  newRingBuf(),
		stderrRing:  newRingBuf(),
		done:        make(chan struct{}),
	}
	j.stdinID = allocStreamID()
	j.stdoutID = allocStreamID()
	if p.Tty {
		j.stderrID = 0
	} else {
		j.stderrID = allocStreamID()
	}

	if p.Tty {
		if err := startTtyJob(j); err != nil {
			return nil, err
		}
	} else {
		if err := startPipeJob(j); err != nil {
			return nil, err
		}
	}

	jobsMu.Lock()
	jobs[j.id] = j
	jobsMu.Unlock()
	go j.stdinLoop()

	if p.TimeoutMs > 0 {
		timeout := time.Duration(p.TimeoutMs) * time.Millisecond
		go func() {
			select {
			case <-j.done:
				return
			case <-time.After(timeout):
				j.mu.Lock()
				if j.exitCode == nil {
					j.timedOut = true
				}
				j.mu.Unlock()
				_ = j.signal("TERM")
				select {
				case <-j.done:
				case <-time.After(2 * time.Second):
					_ = j.signal("KILL")
				}
			}
		}()
	}

	return map[string]any{
		"jobId":          j.id,
		"pid":            j.pid,
		"stdinStreamId":  j.stdinID,
		"stdoutStreamId": j.stdoutID,
		"stderrStreamId": j.stderrID,
	}, nil
}

func startPipeJob(j *job) error {
	stdin, err := j.cmd.StdinPipe()
	if err != nil {
		return err
	}
	j.stdin = stdin
	j.cmd.Stdout = &streamSink{j: j, streamID: j.stdoutID, ring: j.stdoutRing}
	j.cmd.Stderr = &streamSink{j: j, streamID: j.stderrID, ring: j.stderrRing}
	j.cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	if err := j.cmd.Start(); err != nil {
		_ = stdin.Close()
		return err
	}
	j.pid = j.cmd.Process.Pid
	go func() {
		err := j.cmd.Wait()
		finalizeJob(j, exitCodeFromWait(err))
	}()
	return nil
}

func startTtyJob(j *job) error {
	master, err := os.OpenFile("/dev/ptmx", os.O_RDWR|syscall.O_NOCTTY, 0)
	if err != nil {
		return fmt.Errorf("open /dev/ptmx: %w", err)
	}
	var unlock int32 = 0
	if err := ioctlPtr(master.Fd(), tiocSPTLCK, unsafe.Pointer(&unlock)); err != nil {
		_ = master.Close()
		return fmt.Errorf("unlockpt: %w", err)
	}
	var ptn uint32
	if err := ioctlPtr(master.Fd(), tiocGPTN, unsafe.Pointer(&ptn)); err != nil {
		_ = master.Close()
		return fmt.Errorf("ptsname: %w", err)
	}
	slavePath := fmt.Sprintf("/dev/pts/%d", ptn)
	slave, err := os.OpenFile(slavePath, os.O_RDWR|syscall.O_NOCTTY, 0)
	if err != nil {
		_ = master.Close()
		return fmt.Errorf("open %s: %w", slavePath, err)
	}
	_ = resizePty(master, j.cols, j.rows)
	j.cmd.Stdin = slave
	j.cmd.Stdout = slave
	j.cmd.Stderr = slave
	j.cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true, Setctty: true, Ctty: 0}
	if err := j.cmd.Start(); err != nil {
		_ = slave.Close()
		_ = master.Close()
		return err
	}
	_ = slave.Close()
	j.pid = j.cmd.Process.Pid
	j.master = master
	pumpDone := make(chan struct{})
	go func() {
		defer close(pumpDone)
		buf := make([]byte, 16*1024)
		for {
			n, err := master.Read(buf)
			if n > 0 {
				chunk := append([]byte(nil), buf[:n]...)
				j.stdoutRing.Append(chunk)
				offset := 0
				for offset < len(chunk) {
					size := len(chunk) - offset
					if size > maxStreamPayload {
						size = maxStreamPayload
					}
					seq := j.nextSeq(j.stdoutID, size)
					_ = sendFrame(typeStreamData, 0, 0, j.stdoutID, seq, chunk[offset:offset+size])
					offset += size
				}
			}
			if err != nil {
				return
			}
		}
	}()
	go func() {
		err := j.cmd.Wait()
		<-pumpDone
		_ = master.Close()
		finalizeJob(j, exitCodeFromWait(err))
	}()
	return nil
}

func exitCodeFromWait(err error) int {
	if err == nil {
		return 0
	}
	var ee *exec.ExitError
	if errors.As(err, &ee) {
		return ee.ExitCode()
	}
	return -1
}

// ---------- 请求分发 ----------

type rpcRequest struct {
	Method string          `json:"method"`
	Params json.RawMessage `json:"params"`
}

func decodeParams(raw json.RawMessage, dst any) error {
	if len(raw) == 0 || string(raw) == "null" {
		return nil
	}
	return json.Unmarshal(raw, dst)
}

func handleRequest(reqID uint32, payload []byte) []byte {
	var req rpcRequest
	if err := json.Unmarshal(payload, &req); err != nil {
		return errResult("INVALID_JSON", err.Error())
	}
	switch req.Method {
	case "agent.hello":
		return okResult(collectInfo())
	case "ping":
		return okResult(map[string]any{"pong": true, "nowMs": time.Now().UnixMilli()})
	case "agent.ping":
		var p struct {
			Nonce string `json:"nonce"`
		}
		_ = decodeParams(req.Params, &p)
		return okResult(map[string]any{"nonce": p.Nonce, "monotonicMs": time.Now().UnixMilli()})
	case "system.info":
		return okResult(systemInfo())
	case "system.syncClock":
		var p struct {
			UtcMs int64 `json:"utcMs"`
		}
		if err := decodeParams(req.Params, &p); err != nil || p.UtcMs <= 0 {
			return errResult("INVALID_PARAMS", "utcMs required")
		}
		tv := syscall.Timeval{Sec: p.UtcMs / 1000, Usec: (p.UtcMs % 1000) * 1000}
		if err := syscall.Settimeofday(&tv); err != nil {
			return errResult("CLOCK_FAILED", err.Error())
		}
		return okResult(map[string]any{"utcMs": p.UtcMs})
	case "system.shutdown":
		var p struct {
			Reboot bool `json:"reboot"`
		}
		_ = decodeParams(req.Params, &p)
		go func(reboot bool) {
			time.Sleep(350 * time.Millisecond)
			runShutdown(reboot)
		}(p.Reboot)
		return okResult(map[string]any{"accepted": true})
	case "exec.run":
		return handleExecRun(req.Params)
	case "exec.start":
		var p execStartParams
		if err := decodeParams(req.Params, &p); err != nil {
			return errResult("INVALID_PARAMS", err.Error())
		}
		result, err := startJob(p)
		if err != nil {
			code := "EXEC_FAILED"
			if strings.HasPrefix(err.Error(), "command not found") {
				code = "COMMAND_NOT_FOUND"
			}
			return errResult(code, err.Error())
		}
		return okResult(result)
	case "exec.write":
		return handleExecWrite(req.Params)
	case "exec.resize":
		var p struct {
			JobID string `json:"jobId"`
			Cols  int    `json:"cols"`
			Rows  int    `json:"rows"`
		}
		if err := decodeParams(req.Params, &p); err != nil {
			return errResult("INVALID_PARAMS", err.Error())
		}
		j := findJob(p.JobID)
		if j == nil {
			return errResult("JOB_NOT_FOUND", p.JobID)
		}
		if !j.tty || j.master == nil {
			return okResult(map[string]any{"ok": true})
		}
		if err := resizePty(j.master, p.Cols, p.Rows); err != nil {
			return errResult("RESIZE_FAILED", err.Error())
		}
		return okResult(map[string]any{"ok": true})
	case "exec.signal":
		var p struct {
			JobID  string `json:"jobId"`
			Signal string `json:"signal"`
		}
		if err := decodeParams(req.Params, &p); err != nil {
			return errResult("INVALID_PARAMS", err.Error())
		}
		j := findJob(p.JobID)
		if j == nil {
			return errResult("JOB_NOT_FOUND", p.JobID)
		}
		if err := j.signal(p.Signal); err != nil {
			return errResult("SIGNAL_FAILED", err.Error())
		}
		return okResult(map[string]any{"ok": true})
	case "job.list":
		jobsMu.Lock()
		list := make([]map[string]any, 0, len(jobs))
		for _, j := range jobs {
			list = append(list, j.jobJSON())
		}
		jobsMu.Unlock()
		return okResult(map[string]any{"jobs": list})
	case "job.status":
		var p struct {
			JobID string `json:"jobId"`
		}
		_ = decodeParams(req.Params, &p)
		j := findJob(p.JobID)
		if j == nil {
			return errResult("JOB_NOT_FOUND", p.JobID)
		}
		return okResult(map[string]any{"job": j.jobJSON()})
	case "job.wait":
		var p struct {
			JobID string `json:"jobId"`
		}
		if err := decodeParams(req.Params, &p); err != nil || p.JobID == "" {
			return errResult("INVALID_PARAMS", "jobId required")
		}
		j := findJob(p.JobID)
		if j == nil {
			return errResult("JOB_NOT_FOUND", p.JobID)
		}
		<-j.done
		j.mu.Lock()
		exit := 0
		if j.exitCode != nil {
			exit = *j.exitCode
		}
		timedOut := j.timedOut
		j.mu.Unlock()
		return okResult(map[string]any{"jobId": j.id, "exitCode": exit, "timedOut": timedOut})
	case "job.attach":
		return handleJobAttach(req.Params)
	case "fs.stat":
		return handleFsStat(req.Params)
	case "fs.list":
		return handleFsList(req.Params)
	case "fs.read":
		return handleFsRead(req.Params)
	case "fs.write":
		return handleFsWrite(req.Params)
	case "fs.rename":
		var p struct {
			From string `json:"from"`
			Path string `json:"path"`
			To   string `json:"to"`
			Dest string `json:"dest"`
		}
		_ = decodeParams(req.Params, &p)
		from := firstNonEmpty(p.From, p.Path)
		to := firstNonEmpty(p.To, p.Dest)
		if from == "" || to == "" {
			return errResult("INVALID_PARAMS", "from/to required")
		}
		if err := os.Rename(from, to); err != nil {
			return errResult("RENAME_FAILED", err.Error())
		}
		return okResult(map[string]any{"ok": true})
	case "fs.delete":
		var p struct {
			Path string `json:"path"`
		}
		_ = decodeParams(req.Params, &p)
		if p.Path == "" || p.Path == "/" {
			return errResult("INVALID_PARAMS", "path required")
		}
		if err := os.RemoveAll(p.Path); err != nil {
			return errResult("DELETE_FAILED", err.Error())
		}
		return okResult(map[string]any{"ok": true})
	case "fs.mkdir":
		var p struct {
			Path string `json:"path"`
		}
		_ = decodeParams(req.Params, &p)
		if p.Path == "" {
			return errResult("INVALID_PARAMS", "path required")
		}
		if err := os.MkdirAll(p.Path, 0o755); err != nil {
			return errResult("MKDIR_FAILED", err.Error())
		}
		return okResult(map[string]any{"ok": true})
	case "service.list":
		return okResult(map[string]any{"services": listServices()})
	case "service.status":
		var p struct {
			Name string `json:"name"`
		}
		_ = decodeParams(req.Params, &p)
		return okResult(map[string]any{"service": serviceInfo(p.Name)})
	case "service.action":
		var p struct {
			Name   string `json:"name"`
			Action string `json:"action"`
		}
		if err := decodeParams(req.Params, &p); err != nil || p.Name == "" || p.Action == "" {
			return errResult("INVALID_PARAMS", "name/action required")
		}
		if err := serviceAction(p.Name, p.Action); err != nil {
			return errResult("SERVICE_FAILED", err.Error())
		}
		return okResult(map[string]any{"service": serviceInfo(p.Name)})
	case "service.logs":
		var p struct {
			Name string `json:"name"`
			Tail int    `json:"tail"`
		}
		_ = decodeParams(req.Params, &p)
		return okResult(map[string]any{"lines": serviceLogs(p.Name, p.Tail)})
	case "package.index":
		return okResult(map[string]any{"packages": packageIndex()})
	case "package.query":
		var p struct {
			Name string `json:"name"`
		}
		_ = decodeParams(req.Params, &p)
		idx := packageIndex()
		version, ok := idx[p.Name]
		return okResult(map[string]any{"name": p.Name, "installed": ok, "version": version, "source": "guest-index"})
	case "proc.list":
		var p struct {
			Pattern string `json:"pattern"`
		}
		_ = decodeParams(req.Params, &p)
		return okResult(map[string]any{"processes": listProcesses(p.Pattern)})
	case "net.listen":
		var p struct {
			Port  int    `json:"port"`
			Proto string `json:"proto"`
		}
		_ = decodeParams(req.Params, &p)
		return okResult(map[string]any{"listening": isListening(p.Port, p.Proto)})
	case "net.listeners":
		return okResult(map[string]any{
			"listeners":     collectListeners(),
			"internalPorts": internalTCPPorts(),
			"relayPorts":    relayListenPorts(),
		})
	case "net.relay":
		var p struct {
			Port int `json:"port"`
		}
		if err := decodeParams(req.Params, &p); err != nil || p.Port <= 0 || p.Port > 65535 {
			return errResult("INVALID_PARAMS", "port required")
		}
		info, err := ensureRelay(p.Port)
		if err != nil {
			return errResult("RELAY_FAILED", err.Error())
		}
		return okResult(info)
	case "net.relayStop":
		var p struct {
			Port int `json:"port"`
		}
		if err := decodeParams(req.Params, &p); err != nil || p.Port <= 0 || p.Port > 65535 {
			return errResult("INVALID_PARAMS", "port required")
		}
		stopRelay(p.Port)
		return okResult(map[string]any{"stopped": true})
	case "net.relayList":
		return okResult(map[string]any{"relays": relayList()})
	case "share.status":
		return okResult(shareStatus())
	case "share.remount":
		return handleShareRemount()
	default:
		return errResult("UNKNOWN_METHOD", req.Method)
	}
}

func firstNonEmpty(a, b string) string {
	if a != "" {
		return a
	}
	return b
}

func handleExecRun(raw json.RawMessage) []byte {
	var p struct {
		Argv    []string `json:"argv"`
		Timeout int      `json:"timeoutMs"`
	}
	if err := json.Unmarshal(raw, &p); err != nil || len(p.Argv) == 0 {
		return errResult("INVALID_PARAMS", "argv required")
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
		return errResult("EXEC_FAILED", err.Error())
	}
	done := make(chan error, 1)
	go func() { done <- cmd.Wait() }()
	var waitErr error
	select {
	case waitErr = <-done:
	case <-time.After(timeout):
		_ = cmd.Process.Kill()
		<-done
		return errResult("TIMEOUT", "command timed out")
	}
	exitCode := exitCodeFromWait(waitErr)
	return okResult(map[string]any{
		"exitCode": exitCode, "stdout": stdout.String(), "stderr": stderr.String(),
	})
}

func handleExecWrite(raw json.RawMessage) []byte {
	var p struct {
		JobID      string `json:"jobId"`
		Data       string `json:"data"`
		DataBase64 string `json:"dataBase64"`
		EOF        bool   `json:"eof"`
	}
	if err := decodeParams(raw, &p); err != nil || p.JobID == "" {
		return errResult("INVALID_PARAMS", "jobId required")
	}
	j := findJob(p.JobID)
	if j == nil {
		return errResult("JOB_NOT_FOUND", p.JobID)
	}
	var data []byte
	if p.DataBase64 != "" {
		b, err := base64.StdEncoding.DecodeString(p.DataBase64)
		if err != nil {
			return errResult("INVALID_PARAMS", "bad dataBase64")
		}
		data = b
	} else {
		data = []byte(p.Data)
	}
	if len(data) > 0 {
		if err := j.writeStdin(data); err != nil {
			return errResult("WRITE_FAILED", err.Error())
		}
	}
	if p.EOF {
		j.closeStdin()
	}
	return okResult(map[string]any{"accepted": true})
}

func handleJobAttach(raw json.RawMessage) []byte {
	var p struct {
		JobID         string `json:"jobId"`
		LastStdoutSeq int64  `json:"lastStdoutSeq"`
		LastStderrSeq int64  `json:"lastStderrSeq"`
	}
	if err := decodeParams(raw, &p); err != nil || p.JobID == "" {
		return errResult("INVALID_PARAMS", "jobId required")
	}
	j := findJob(p.JobID)
	if j == nil {
		return errResult("JOB_NOT_FOUND", p.JobID)
	}
	outData, outStart := j.stdoutRing.Tail()
	errData, errStart := j.stderrRing.Tail()
	reply := map[string]any{
		"job":              j.jobJSON(),
		"stdinStreamId":    j.stdinID,
		"stdoutStreamId":   j.stdoutID,
		"stderrStreamId":   j.stderrID,
		"stdoutTailBase64": base64.StdEncoding.EncodeToString(outData),
		"stdoutStartSeq":   outStart,
		"stderrTailBase64": base64.StdEncoding.EncodeToString(errData),
		"stderrStartSeq":   errStart,
		"stdoutGap":        p.LastStdoutSeq > 0 && p.LastStdoutSeq < outStart,
		"stderrGap":        p.LastStderrSeq > 0 && p.LastStderrSeq < errStart,
	}
	return okResult(reply)
}

// ---------- 系统信息 ----------

func statfsInfo(path string) (total uint64, used uint64) {
	var st syscall.Statfs_t
	if err := syscall.Statfs(path, &st); err != nil {
		return 0, 0
	}
	total = st.Blocks * uint64(st.Bsize)
	free := st.Bfree * uint64(st.Bsize)
	if total >= free {
		used = total - free
	}
	return
}

func firstIPv4() string {
	ifaces, err := net.Interfaces()
	if err != nil {
		return ""
	}
	for _, iface := range ifaces {
		if iface.Flags&net.FlagLoopback != 0 || iface.Flags&net.FlagUp == 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, addr := range addrs {
			if ipnet, ok := addr.(*net.IPNet); ok {
				if v4 := ipnet.IP.To4(); v4 != nil {
					return v4.String()
				}
			}
		}
	}
	return ""
}

func systemInfo() map[string]any {
	memTotal, memAvail := readMemInfo()
	rootTotal, rootUsed := statfsInfo("/")
	dataTotal, dataUsed := statfsInfo("/data")
	load1 := ""
	if fields := strings.Fields(readTrimmed("/proc/loadavg")); len(fields) > 0 {
		load1 = fields[0]
	}
	info := collectInfo()
	info["uptimeMs"] = readUptimeMs()
	info["memoryTotalBytes"] = memTotal
	info["memoryAvailableBytes"] = memAvail
	info["diskSystemTotalBytes"] = rootTotal
	info["diskSystemUsedBytes"] = rootUsed
	info["diskDataTotalBytes"] = dataTotal
	info["diskDataUsedBytes"] = dataUsed
	info["ipv4"] = firstIPv4()
	info["load1"] = load1
	info["workspaceMounted"] = workspaceMounted()
	info["dataMounted"] = dataDiskMounted()
	info["imageVersion"] = readImageVersion()
	info["dataFormatVersion"] = 1
	delete(info, "uptimeSec")
	delete(info, "capabilities")
	return info
}

func runShutdown(reboot bool) {
	// 新系统盘提供干净关机脚本：先 sync、停常见写盘服务并卸载数据盘，减少下次启动的 ext4 恢复耗时
	if pathExists("/usr/local/sbin/wmb-clean-shutdown") {
		cleanArgs := []string{}
		if reboot {
			cleanArgs = append(cleanArgs, "--reboot")
		}
		if err := exec.Command("/usr/local/sbin/wmb-clean-shutdown", cleanArgs...).Run(); err == nil {
			return
		}
	}
	args := []string{"poweroff", "-f"}
	if reboot {
		args = []string{"reboot", "-f"}
	}
	paths := []string{"/sbin/" + args[0], "/bin/" + args[0], "/usr/sbin/" + args[0]}
	for _, p := range paths {
		if pathExists(p) {
			if err := exec.Command(p, args[1:]...).Run(); err == nil {
				return
			}
		}
	}
	_ = exec.Command("/bin/busybox", args...).Run()
}

// ---------- 文件系统 ----------

func fileStatMap(path string, info os.FileInfo) map[string]any {
	isLink := info.Mode()&os.ModeSymlink != 0
	return map[string]any{
		"path":         path,
		"name":         info.Name(),
		"isDirectory":  info.IsDir(),
		"isSymlink":    isLink,
		"size":         info.Size(),
		"mode":         int(info.Mode().Perm()),
		"modifiedAtMs": info.ModTime().UnixMilli(),
	}
}

func handleFsStat(raw json.RawMessage) []byte {
	var p struct {
		Path string `json:"path"`
	}
	_ = decodeParams(raw, &p)
	if p.Path == "" {
		return errResult("INVALID_PARAMS", "path required")
	}
	info, err := os.Lstat(p.Path)
	if err != nil {
		return okResult(map[string]any{"exists": false, "stat": nil})
	}
	return okResult(map[string]any{"exists": true, "stat": fileStatMap(p.Path, info)})
}

func handleFsList(raw json.RawMessage) []byte {
	var p struct {
		Path string `json:"path"`
	}
	_ = decodeParams(raw, &p)
	if p.Path == "" {
		p.Path = "/"
	}
	entries, err := os.ReadDir(p.Path)
	if err != nil {
		return errResult("LIST_FAILED", err.Error())
	}
	out := make([]map[string]any, 0, len(entries))
	for _, entry := range entries {
		full := filepath.Join(p.Path, entry.Name())
		info, err := os.Lstat(full)
		if err != nil {
			continue
		}
		out = append(out, fileStatMap(full, info))
	}
	sort.Slice(out, func(i, k int) bool { return out[i]["name"].(string) < out[k]["name"].(string) })
	return okResult(map[string]any{"entries": out})
}

func handleFsRead(raw json.RawMessage) []byte {
	var p struct {
		Path   string `json:"path"`
		Offset int64  `json:"offset"`
		Limit  int64  `json:"limit"`
	}
	if err := decodeParams(raw, &p); err != nil || p.Path == "" {
		return errResult("INVALID_PARAMS", "path required")
	}
	f, err := os.Open(p.Path)
	if err != nil {
		return errResult("READ_FAILED", err.Error())
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return errResult("READ_FAILED", err.Error())
	}
	if p.Offset < 0 {
		p.Offset = 0
	}
	if p.Limit <= 0 {
		p.Limit = 512 * 1024
	}
	if p.Limit > 512*1024 {
		p.Limit = 512 * 1024
	}
	if p.Offset > info.Size() {
		return okResult(map[string]any{"dataBase64": "", "size": 0})
	}
	if rem := info.Size() - p.Offset; p.Limit > rem {
		p.Limit = rem
	}
	if _, err := f.Seek(p.Offset, io.SeekStart); err != nil {
		return errResult("READ_FAILED", err.Error())
	}
	buf := make([]byte, p.Limit)
	n, err := io.ReadFull(f, buf)
	if err != nil && err != io.EOF && err != io.ErrUnexpectedEOF {
		return errResult("READ_FAILED", err.Error())
	}
	buf = buf[:n]
	return okResult(map[string]any{"dataBase64": base64.StdEncoding.EncodeToString(buf), "size": len(buf)})
}

func handleFsWrite(raw json.RawMessage) []byte {
	var p struct {
		Path       string `json:"path"`
		DataBase64 string `json:"dataBase64"`
		Append     bool   `json:"append"`
		Truncate   bool   `json:"truncate"`
	}
	if err := decodeParams(raw, &p); err != nil || p.Path == "" {
		return errResult("INVALID_PARAMS", "path required")
	}
	data, err := base64.StdEncoding.DecodeString(p.DataBase64)
	if err != nil {
		return errResult("INVALID_PARAMS", "bad dataBase64")
	}
	if err := os.MkdirAll(filepath.Dir(p.Path), 0o755); err != nil {
		return errResult("WRITE_FAILED", err.Error())
	}
	flags := os.O_CREATE | os.O_WRONLY
	if p.Append {
		flags |= os.O_APPEND
	}
	if p.Truncate {
		flags |= os.O_TRUNC
	}
	f, err := os.OpenFile(p.Path, flags, 0o644)
	if err != nil {
		return errResult("WRITE_FAILED", err.Error())
	}
	defer f.Close()
	if !p.Append && !p.Truncate {
		_ = f.Truncate(0)
		_, _ = f.Seek(0, io.SeekStart)
	}
	if _, err := f.Write(data); err != nil {
		return errResult("WRITE_FAILED", err.Error())
	}
	return okResult(map[string]any{"ok": true, "written": len(data)})
}

// ---------- 服务 ----------

func rcServicePath() string {
	for _, p := range []string{"/sbin/rc-service", "/usr/sbin/rc-service", "/bin/rc-service"} {
		if pathExists(p) {
			return p
		}
	}
	return ""
}

func listServices() []map[string]any {
	waitOpenRCBackground()
	names := map[string]bool{}
	if rc := rcServicePath(); rc != "" {
		if out, err := exec.Command(rc, "--list").Output(); err == nil {
			for _, line := range strings.Split(string(out), "\n") {
				name := strings.TrimSpace(line)
				if name != "" && !strings.Contains(name, " ") {
					names[name] = true
				}
			}
		}
	}
	if entries, err := os.ReadDir("/etc/init.d"); err == nil {
		for _, e := range entries {
			if !e.IsDir() {
				names[e.Name()] = true
			}
		}
	}
	list := make([]string, 0, len(names))
	for n := range names {
		list = append(list, n)
	}
	sort.Strings(list)
	out := make([]map[string]any, 0, len(list))
	for _, n := range list {
		out = append(out, serviceInfo(n))
	}
	return out
}

func serviceInfo(name string) map[string]any {
	running := false
	if rc := rcServicePath(); rc != "" && name != "" {
		if err := exec.Command(rc, name, "status").Run(); err == nil {
			running = true
		}
	} else if name != "" {
		if err := exec.Command("/etc/init.d/"+name, "status").Run(); err == nil {
			running = true
		}
	}
	autoStart := false
	for _, level := range []string{"default", "sysinit", "boot"} {
		if _, err := os.Lstat(filepath.Join("/etc/runlevels", level, name)); err == nil {
			autoStart = true
			break
		}
	}
	return map[string]any{"name": name, "running": running, "autoStart": autoStart, "detail": ""}
}

func waitOpenRCBackground() {
	if pathExists("/run/openrc-bg.done") {
		return
	}
	if pathExists("/usr/local/sbin/wmb-wait-openrc") {
		_ = exec.Command("/usr/local/sbin/wmb-wait-openrc", "20").Run()
	}
}

func serviceAction(name, action string) error {
	act := strings.ToLower(action)
	switch act {
	case "start", "stop", "restart", "status", "reload":
	default:
		return fmt.Errorf("unsupported action %s", action)
	}
	waitOpenRCBackground()
	if rc := rcServicePath(); rc != "" {
		out, err := exec.Command(rc, name, act).CombinedOutput()
		if err != nil {
			return fmt.Errorf("%v: %s", err, strings.TrimSpace(string(out)))
		}
		return nil
	}
	script := "/etc/init.d/" + name
	if !pathExists(script) {
		return fmt.Errorf("service not found: %s", name)
	}
	out, err := exec.Command(script, act).CombinedOutput()
	if err != nil {
		return fmt.Errorf("%v: %s", err, strings.TrimSpace(string(out)))
	}
	return nil
}

func serviceLogs(name string, tail int) []string {
	if tail <= 0 || tail > 500 {
		tail = 100
	}
	var text string
	for _, p := range []string{"/var/log/" + name + ".log", "/var/log/messages"} {
		if b, err := os.ReadFile(p); err == nil {
			text = string(b)
			break
		}
	}
	if text == "" {
		return []string{}
	}
	lines := strings.Split(strings.TrimRight(text, "\n"), "\n")
	if len(lines) > tail {
		lines = lines[len(lines)-tail:]
	}
	return lines
}

// ---------- 包索引 ----------

func packageIndex() map[string]string {
	out := map[string]string{}
	f, err := os.Open("/lib/apk/db/installed")
	if err != nil {
		return out
	}
	defer f.Close()
	scanner := bufio.NewScanner(f)
	scanner.Buffer(make([]byte, 0, 64*1024), 1024*1024)
	name, version := "", ""
	flush := func() {
		if name != "" {
			out[name] = version
		}
		name, version = "", ""
	}
	for scanner.Scan() {
		line := scanner.Text()
		if line == "" {
			flush()
			continue
		}
		if strings.HasPrefix(line, "P:") {
			name = strings.TrimSpace(line[2:])
		} else if strings.HasPrefix(line, "V:") {
			version = strings.TrimSpace(line[2:])
		}
	}
	flush()
	return out
}

// ---------- 进程与端口 ----------

func listProcesses(pattern string) []map[string]any {
	entries, err := os.ReadDir("/proc")
	if err != nil {
		return []map[string]any{}
	}
	pat := strings.ToLower(pattern)
	out := make([]map[string]any, 0)
	for _, e := range entries {
		if !e.IsDir() {
			continue
		}
		pid, err := strconv.Atoi(e.Name())
		if err != nil {
			continue
		}
		comm := readTrimmed(filepath.Join("/proc", e.Name(), "comm"))
		rawCmd, _ := os.ReadFile(filepath.Join("/proc", e.Name(), "cmdline"))
		cmdline := strings.TrimSpace(strings.ReplaceAll(string(rawCmd), "\x00", " "))
		statBytes, _ := os.ReadFile(filepath.Join("/proc", e.Name(), "stat"))
		ppid := 0
		if i := strings.LastIndex(string(statBytes), ") "); i >= 0 {
			fields := strings.Fields(string(statBytes[i+2:]))
			if len(fields) >= 2 {
				ppid, _ = strconv.Atoi(fields[1])
			}
		}
		if pat != "" && !strings.Contains(strings.ToLower(comm), pat) && !strings.Contains(strings.ToLower(cmdline), pat) {
			continue
		}
		out = append(out, map[string]any{"pid": pid, "ppid": ppid, "name": comm, "command": cmdline})
	}
	sort.Slice(out, func(i, j int) bool { return out[i]["pid"].(int) < out[j]["pid"].(int) })
	return out
}

func isListening(port int, proto string) bool {
	if port <= 0 || port > 65535 {
		return false
	}
	proto = strings.ToLower(proto)
	if proto == "" {
		proto = "tcp"
	}
	var files []string
	if proto == "udp" {
		files = []string{"/proc/net/udp", "/proc/net/udp6"}
	} else {
		files = []string{"/proc/net/tcp", "/proc/net/tcp6"}
	}
	target := fmt.Sprintf(":%04X", port)
	for _, file := range files {
		f, err := os.Open(file)
		if err != nil {
			continue
		}
		scanner := bufio.NewScanner(f)
		first := true
		for scanner.Scan() {
			if first {
				first = false
				continue
			}
			fields := strings.Fields(scanner.Text())
			if len(fields) < 4 {
				continue
			}
			local := strings.ToUpper(fields[1])
			state := strings.ToUpper(fields[3])
			if !strings.HasSuffix(local, target) {
				continue
			}
			if proto == "udp" {
				if state == "07" || state == "01" {
					f.Close()
					return true
				}
			} else if state == "0A" {
				f.Close()
				return true
			}
		}
		f.Close()
	}
	return false
}

// ---------- 自动端口发现与回环中继 ----------

var (
	httpAddrMu     sync.RWMutex
	httpListenAddr = "127.0.0.1:18080"
)

func setHTTPListenAddr(addr string) {
	httpAddrMu.Lock()
	httpListenAddr = addr
	httpAddrMu.Unlock()
}

func currentHTTPAddr() string {
	httpAddrMu.RLock()
	defer httpAddrMu.RUnlock()
	return httpListenAddr
}

func internalTCPPorts() []int {
	addr := currentHTTPAddr()
	if addr == "" {
		return []int{}
	}
	_, portStr, err := net.SplitHostPort(addr)
	if err != nil {
		return []int{}
	}
	p, err := strconv.Atoi(portStr)
	if err != nil || p <= 0 || p > 65535 {
		return []int{}
	}
	return []int{p}
}

type procListener struct {
	Proto  string `json:"proto"`
	Family string `json:"family"`
	Addr   string `json:"addr"`
	Port   int    `json:"port"`
	Scope  string `json:"scope"`
}

func parseHexAddr(h string) net.IP {
	raw, err := hex.DecodeString(h)
	if err != nil {
		return nil
	}
	if len(raw) == 4 {
		ip := make(net.IP, 4)
		binary.BigEndian.PutUint32(ip, binary.LittleEndian.Uint32(raw))
		return ip
	}
	if len(raw) == 16 {
		ip := make(net.IP, 16)
		for i := 0; i < 16; i += 4 {
			binary.BigEndian.PutUint32(ip[i:i+4], binary.LittleEndian.Uint32(raw[i:i+4]))
		}
		if v4 := ip.To4(); v4 != nil {
			return v4
		}
		return ip
	}
	return nil
}

func classifyScope(ip net.IP) string {
	if ip == nil {
		return "other"
	}
	if v4 := ip.To4(); v4 != nil {
		ip = v4
	}
	if ip.IsUnspecified() {
		return "wildcard"
	}
	if ip.IsLoopback() {
		return "loopback"
	}
	return "interface"
}

func parseProcListeners(file, family string) []procListener {
	out := []procListener{}
	f, err := os.Open(file)
	if err != nil {
		return out
	}
	defer f.Close()
	scanner := bufio.NewScanner(f)
	first := true
	for scanner.Scan() {
		if first {
			first = false
			continue
		}
		fields := strings.Fields(scanner.Text())
		if len(fields) < 4 {
			continue
		}
		local := strings.ToUpper(fields[1])
		state := strings.ToUpper(fields[3])
		if state != "0A" { // TCP_LISTEN
			continue
		}
		idx := strings.LastIndex(local, ":")
		if idx <= 0 || idx+1 >= len(local) {
			continue
		}
		port64, err := strconv.ParseUint(local[idx+1:], 16, 32)
		if err != nil || port64 <= 0 || port64 > 65535 {
			continue
		}
		ip := parseHexAddr(local[:idx])
		if ip == nil {
			continue
		}
		out = append(out, procListener{
			Proto:  "tcp",
			Family: family,
			Addr:   ip.String(),
			Port:   int(port64),
			Scope:  classifyScope(ip),
		})
	}
	return out
}

func collectListeners() []procListener {
	internal := map[int]bool{}
	for _, p := range internalTCPPorts() {
		internal[p] = true
	}
	for _, p := range relayListenPorts() {
		internal[p] = true
	}
	seen := map[string]bool{}
	out := []procListener{}
	files := []struct{ path, family string }{{"/proc/net/tcp", "ipv4"}, {"/proc/net/tcp6", "ipv6"}}
	for _, file := range files {
		for _, e := range parseProcListeners(file.path, file.family) {
			if internal[e.Port] {
				continue
			}
			key := e.Addr + ":" + strconv.Itoa(e.Port)
			if seen[key] {
				continue
			}
			seen[key] = true
			out = append(out, e)
		}
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].Port != out[j].Port {
			return out[i].Port < out[j].Port
		}
		return out[i].Addr < out[j].Addr
	})
	return out
}

type tcpRelay struct {
	TargetPort int
	ListenPort int
	listener   net.Listener
	closed     chan struct{}
	closeOnce  sync.Once
	conns      chan struct{}
}

func (r *tcpRelay) close() {
	r.closeOnce.Do(func() {
		close(r.closed)
		_ = r.listener.Close()
	})
}

var (
	relayMu       sync.Mutex
	relayByTarget = map[int]*tcpRelay{}
)

// ensureRelay 为只监听 127.0.0.1 的服务建立 0.0.0.0 中继，让 QEMU hostfwd 可达。
// 中继端口取独立的高位端口段，避免与用户服务端口冲突；同一目标端口幂等复用。
func ensureRelay(targetPort int) (map[string]any, error) {
	if targetPort <= 0 || targetPort > 65535 {
		return nil, errors.New("invalid target port")
	}
	for _, p := range internalTCPPorts() {
		if p == targetPort {
			return nil, errors.New("refusing to relay agent internal port")
		}
	}
	relayMu.Lock()
	defer relayMu.Unlock()
	if r, ok := relayByTarget[targetPort]; ok {
		return map[string]any{
			"port": targetPort, "targetPort": targetPort,
			"listenPort": r.ListenPort, "listenAddr": "0.0.0.0",
		}, nil
	}
	used := map[int]bool{targetPort: true}
	for _, p := range internalTCPPorts() {
		used[p] = true
	}
	for _, r := range relayByTarget {
		used[r.ListenPort] = true
	}
	for _, l := range parseProcListeners("/proc/net/tcp", "ipv4") {
		used[l.Port] = true
	}
	var ln net.Listener
	listenPort := 0
	for p := 39100; p <= 39999; p++ {
		if used[p] {
			continue
		}
		try, err := net.Listen("tcp4", fmt.Sprintf("0.0.0.0:%d", p))
		if err != nil {
			continue
		}
		ln = try
		listenPort = p
		break
	}
	if ln == nil {
		return nil, errors.New("no free relay port in 39100-39999")
	}
	r := &tcpRelay{
		TargetPort: targetPort,
		ListenPort: listenPort,
		listener:   ln,
		closed:     make(chan struct{}),
		conns:      make(chan struct{}, maxRelayConnections),
	}
	relayByTarget[targetPort] = r
	go r.serve()
	return map[string]any{
		"port": targetPort, "targetPort": targetPort,
		"listenPort": listenPort, "listenAddr": "0.0.0.0",
	}, nil
}

func (r *tcpRelay) serve() {
	for {
		conn, err := r.listener.Accept()
		if err != nil {
			select {
			case <-r.closed:
				return
			default:
			}
			if strings.Contains(err.Error(), "use of closed") {
				return
			}
			time.Sleep(100 * time.Millisecond)
			continue
		}
		select {
		case r.conns <- struct{}{}:
			go func() {
				defer func() { <-r.conns }()
				r.pipe(conn)
			}()
		default:
			// 单 relay 并发上限：超过后直接拒绝新连接，防止异常客户端拖垮 guest。
			_ = conn.Close()
		}
	}
}

// pipe 双向转发并完整传递 TCP 半关闭：单侧写完后只 CloseWrite，
// 另一方向继续把长响应写完，不再像旧实现那样 2 秒后强制关闭两端。
func (r *tcpRelay) pipe(client net.Conn) {
	defer client.Close()
	upstream, err := net.DialTimeout("tcp4", fmt.Sprintf("127.0.0.1:%d", r.TargetPort), 3*time.Second)
	if err != nil {
		return
	}
	defer upstream.Close()
	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		if _, err := io.Copy(upstream, client); err != nil {
			_ = upstream.Close()
			_ = client.Close()
			return
		}
		if tcp, ok := upstream.(*net.TCPConn); ok {
			_ = tcp.CloseWrite()
		}
	}()
	go func() {
		defer wg.Done()
		if _, err := io.Copy(client, upstream); err != nil {
			_ = client.Close()
			_ = upstream.Close()
			return
		}
		if tcp, ok := client.(*net.TCPConn); ok {
			_ = tcp.CloseWrite()
		}
	}()
	wg.Wait()
}

func stopRelay(targetPort int) {
	relayMu.Lock()
	r, ok := relayByTarget[targetPort]
	if ok {
		delete(relayByTarget, targetPort)
	}
	relayMu.Unlock()
	if ok && r != nil {
		r.close()
	}
}

func relayListenPorts() []int {
	relayMu.Lock()
	defer relayMu.Unlock()
	out := make([]int, 0, len(relayByTarget))
	for _, r := range relayByTarget {
		out = append(out, r.ListenPort)
	}
	sort.Ints(out)
	return out
}

func relayList() []map[string]any {
	relayMu.Lock()
	defer relayMu.Unlock()
	out := make([]map[string]any, 0, len(relayByTarget))
	for _, r := range relayByTarget {
		out = append(out, map[string]any{
			"port": r.TargetPort, "targetPort": r.TargetPort,
			"listenPort": r.ListenPort, "listenAddr": "0.0.0.0",
		})
	}
	sort.Slice(out, func(i, j int) bool { return out[i]["port"].(int) < out[j]["port"].(int) })
	return out
}

func shareStatus() map[string]any {
	mounted := pathExists("/mnt/host/workspace")
	mode := "local"
	if mounted {
		mode = "shared"
	}
	return map[string]any{
		"mode":     mode,
		"mounted":  mounted,
		"hostRoot": "/mnt/host",
		"target":   "/root",
	}
}

func handleShareRemount() []byte {
	if !pathExists("/mnt/host/workspace") {
		_ = exec.Command("mkdir", "-p", "/mnt/host").Run()
		if err := exec.Command("mount", "-t", "9p", "-o", "trans=virtio,version=9p2000.L,msize=262144", "hostshare", "/mnt/host").Run(); err != nil {
			return errResult("MOUNT_FAILED", err.Error())
		}
	}
	return okResult(shareStatus())
}

// ---------- 连接循环 ----------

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
		_, _ = io.WriteString(w, "wmb-agent\n")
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
	httpAddr := flag.String("http", "127.0.0.1:18080", "status HTTP listen address (empty disables)")
	flag.Parse()
	setHTTPListenAddr(*httpAddr)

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

var requestGate = make(chan struct{}, maxConcurrentRequests)

func serve(f *os.File) {
	connMu.Lock()
	currentConn = f
	connMu.Unlock()
	defer func() {
		connMu.Lock()
		if currentConn == f {
			currentConn = nil
		}
		connMu.Unlock()
	}()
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
		switch h.Type {
		case typeHello:
			_ = sendFrame(typeHelloAck, 0, h.RequestID, 0, 0, mustJSON(collectInfo()))
		case typePing:
			_ = sendFrame(typePong, 0, h.RequestID, 0, 0, payload)
		case typeRequest:
			reqID := h.RequestID
			body := payload
			select {
			case requestGate <- struct{}{}:
				go func() {
					defer func() { <-requestGate }()
					resp := handleRequest(reqID, body)
					_ = sendFrame(typeResponse, 0, reqID, 0, 0, resp)
				}()
			default:
				_ = sendFrame(typeResponse, 0, reqID, 0, 0, errResult("AGENT_BUSY", "too many concurrent requests"))
			}
		case typeStreamData:
			if h.Flags&flagStdin != 0 {
				streamID := h.StreamID
				data := append([]byte(nil), payload...)
				jobsMu.Lock()
				var target *job
				for _, j := range jobs {
					if j.stdinID == streamID {
						target = j
						break
					}
				}
				jobsMu.Unlock()
				if target != nil {
					select {
					case target.streamIn <- stdinEvent{data: data}:
					default:
						logf("stdin queue full for job %s, dropping input chunk", target.id)
					}
				}
			}
		case typeStreamEnd:
			if h.Flags&flagStdin != 0 {
				jobsMu.Lock()
				var target *job
				for _, j := range jobs {
					if j.stdinID == h.StreamID {
						target = j
						break
					}
				}
				jobsMu.Unlock()
				if target != nil {
					target.eofOnce.Do(func() { close(target.stdinEOF) })
				}
			}
		default:
			logf("ignoring frame type %d", h.Type)
		}
	}
}
