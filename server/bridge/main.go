// dalapp-rpc forwards one bounded request at a time. The SSH launcher holds
// the shared deployment lock. Only the daemon parses or authenticates JSON.
package main

import (
	"bytes"
	"io"
	"net"
	"os"
	"strconv"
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

func exchange(path string, request []byte, limit int) bool {
	conn, err := net.DialTimeout("unix", path, 5*time.Second)
	if err != nil {
		// Only a failed dial proves no request reached the daemon. Readiness probes may retry.
		_, _ = os.Stdout.WriteString("{\"ok\":false,\"error\":\"UNAVAILABLE\"}\n")
		return false
	}
	defer conn.Close()
	if _, err = conn.Write(request); err != nil {
		return false
	}
	reply := frame(conn, limit)
	if reply == nil {
		return false
	}
	_, err = os.Stdout.Write(reply)
	return err == nil
}

func main() {
	if len(os.Args) != 4 {
		os.Exit(2)
	}
	requestLimit, a := strconv.Atoi(os.Args[2])
	replyLimit, b := strconv.Atoi(os.Args[3])
	if a != nil || b != nil || requestLimit <= 0 || replyLimit <= 0 {
		os.Exit(2)
	}
	// Bound even blocked SSH stdin/stdout. Never replay after a lost reply.
	expire := func() { os.Exit(1) }
	for {
		idle := time.AfterFunc(time.Minute, expire)
		request := frame(os.Stdin, requestLimit)
		if !idle.Stop() || request == nil {
			return
		}
		deadline := time.AfterFunc(2*time.Minute, expire)
		if !exchange(os.Args[1], request, replyLimit) || !deadline.Stop() {
			return
		}
	}
}
