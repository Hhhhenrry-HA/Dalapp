// dalapp-rpc forwards one bounded request at a time. Management holds the
// deployment lock for the session; a forced client takes it per exchange.
// Only the daemon parses or authenticates JSON.
package main

import (
	"bytes"
	"io"
	"net"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"syscall"
	"time"
)

// Match readDalappFrame: limits exclude LF, and a second payload in the
// same read is invalid. Never dispatch a prefix of a malformed request.
func frame(r io.Reader, limit int) []byte {
	var data bytes.Buffer
	var chunk [8192]byte
	for {
		n, err := r.Read(chunk[:])
		end := bytes.IndexByte(chunk[:n], '\n')
		if end >= 0 {
			if end+1 != n || data.Len()+end == 0 || end > limit-data.Len() {
				return nil
			}
			data.Write(chunk[:n])
			return data.Bytes()
		}
		if err != nil || n > limit-data.Len() {
			return nil
		}
		data.Write(chunk[:n])
	}
}

type route struct {
	path, root, binary, lock string
	header                   []byte
}

// The key's forced command passes only the two validated ids and the package's
// limits. Neither the requested SSH command nor HOME can select an executable,
// socket or identity. Never fall back to the management route.
func clientRoute(home, client string) *route {
	id := regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)
	if !id.MatchString(home) || !id.MatchString(client) || os.Getenv("SSH_ORIGINAL_COMMAND") != "dalapp-client-v1" {
		return nil
	}
	binary, err := os.Executable()
	if err != nil || !filepath.IsAbs(binary) {
		return nil
	}
	root := filepath.Dir(filepath.Dir(filepath.Dir(binary)))
	account := filepath.Dir(filepath.Dir(filepath.Dir(root)))
	if filepath.Join(account, ".local/share/dalapp-server") != root || filepath.Join(root, "current/libexec", filepath.Base(binary)) != binary {
		return nil
	}
	return &route{path: filepath.Join(root, "data/api.sock"), root: root, binary: binary,
		lock: filepath.Join(account, ".dalapp-server-lock-v1"), header: []byte("!d1:" + home + ":" + client + ":")}
}

// Do not hold a deployment open while waiting for input or a slow SSH reader.
// A process from a replaced release cannot reattach after activation.
func (r *route) acquire() *os.File {
	f, err := os.OpenFile(r.lock, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return nil
	}
	valid := false
	defer func() {
		if !valid {
			f.Close()
		}
	}()
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Sys().(*syscall.Stat_t).Uid != uint32(os.Geteuid()) ||
		syscall.Flock(int(f.Fd()), syscall.LOCK_SH|syscall.LOCK_NB) != nil {
		return nil
	}
	for _, name := range []string{"pending", "committed"} {
		if _, err := os.Lstat(filepath.Join(r.root, name)); !os.IsNotExist(err) {
			return nil
		}
	}
	for _, name := range []string{"current", "current/libexec", "data"} {
		if dir, err := os.Lstat(filepath.Join(r.root, name)); err != nil || !dir.IsDir() {
			return nil
		}
	}
	installed, err := os.Lstat(r.binary)
	running, procErr := os.Stat("/proc/self/exe")
	if err != nil || procErr != nil || !installed.Mode().IsRegular() || !os.SameFile(installed, running) {
		return nil
	}
	valid = true
	return f
}

func (r *route) exchange(request []byte, limit int) []byte {
	if r.header != nil {
		lock := r.acquire()
		if lock == nil {
			return nil
		}
		defer lock.Close()
	}
	conn, err := net.DialTimeout("unix", r.path, 5*time.Second)
	if err != nil {
		// Only a failed dial proves no request reached the daemon. Readiness probes may retry.
		_, _ = os.Stdout.WriteString("{\"ok\":false,\"error\":\"UNAVAILABLE\"}\n")
		return nil
	}
	defer conn.Close()
	if r.header != nil {
		if _, err = conn.Write(r.header); err != nil {
			return nil
		}
	}
	if _, err = conn.Write(request); err != nil {
		return nil
	}
	return frame(conn, limit)
}

func main() {
	var target *route
	switch {
	case len(os.Args) == 6 && os.Args[1] == "client-v1":
		target = clientRoute(os.Args[2], os.Args[3])
	case len(os.Args) == 4 && os.Args[1] != "client-v1":
		target = &route{path: os.Args[1]}
	}
	if target == nil {
		os.Exit(2)
	}
	requestLimit, a := strconv.Atoi(os.Args[len(os.Args)-2])
	replyLimit, b := strconv.Atoi(os.Args[len(os.Args)-1])
	if a != nil || b != nil || requestLimit <= 0 || replyLimit <= 0 {
		os.Exit(2)
	}
	// The forced process has a finite lease even if a revoked client keeps sending pings.
	// A new exec on an existing SSH connection still needs a fresh application proof.
	expire := func() { os.Exit(1) }
	if target.header != nil {
		lease := time.AfterFunc(15*time.Minute, expire)
		defer lease.Stop()
	}
	// Bound even blocked SSH stdin/stdout. Never replay after a lost reply.
	for {
		idle := time.AfterFunc(time.Minute, expire)
		request := frame(os.Stdin, requestLimit)
		if !idle.Stop() || request == nil {
			return
		}
		deadline := time.AfterFunc(2*time.Minute, expire)
		reply := target.exchange(request, replyLimit)
		if reply == nil {
			return
		}
		if _, err := os.Stdout.Write(reply); err != nil || !deadline.Stop() {
			return
		}
	}
}
