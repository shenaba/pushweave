// Local PushWeave end-to-end benchmark. The runner starts all services on loopback.
package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"math"
	"net"
	"net/http"
	"os"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/coder/websocket"
)

type result struct {
	Token, ID  string
	Recipients int
}

var admin = os.Getenv("PUSHWEAVE_ADMIN_KEY")
var transport = &http.Transport{MaxIdleConnsPerHost: 64}
var client = &http.Client{Transport: transport, CheckRedirect: func(*http.Request, []*http.Request) error {
	return http.ErrUseLastResponse
}}

// Optional, loopback-only source port range for machines with a small ephemeral pool.
// Let the OS reject in-use ports. Never enable port reuse or change host limits.
func useLocalPorts(first int) {
	var next atomic.Int64
	next.Store(int64(first - 1))
	transport.DialContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
		for {
			port := int(next.Add(1))
			if port >= 49152 {
				return nil, errors.New("local source port range exhausted")
			}
			dial := net.Dialer{LocalAddr: &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: port}}
			c, err := dial.DialContext(ctx, "tcp4", addr)
			if errors.Is(err, syscall.EADDRINUSE) {
				continue
			}
			return c, err
		}
	}
}

var errorsMu sync.Mutex
var problems = map[string]int{}

func problem(reason string) {
	errorsMu.Lock()
	problems[reason]++
	errorsMu.Unlock()
}

func post(addr, path, body string) (result, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	req, _ := http.NewRequestWithContext(ctx, "POST", "http://"+addr+"/message/"+path, strings.NewReader(body))
	req.Header.Set("Authorization", "Bearer "+admin)
	req.Header.Set("Content-Type", "application/json")
	resp, err := client.Do(req)
	if err != nil {
		return result{}, err
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(resp.Body)
	if err != nil {
		return result{}, err
	}
	var response struct{ Data result }
	if resp.StatusCode != 200 {
		return result{}, fmt.Errorf("status %d", resp.StatusCode)
	}
	err = json.Unmarshal(data, &response)
	return response.Data, err
}

type round struct {
	phase string
	start time.Time
	mu    sync.Mutex
	id    string
	// Slot i belongs to exactly one authenticated connection. Zero means absent.
	receive, ack                            []int64
	arrivals, receipts                      atomic.Int64
	duplicate, extraAck, rejected, mismatch int
	httpMS                                  float64
	accepted                                bool
}

type peer struct {
	conn         *websocket.Conn
	pings, pongs atomic.Int64
	closed       atomic.Bool
}

var rounds []*round
var peers []peer
var stopping atomic.Bool
var live atomic.Int64
var payload = strings.Repeat("x", 256)

func (p *peer) send(text string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
	defer cancel()
	return p.conn.Write(ctx, websocket.MessageText, []byte(text))
}

func (p *peer) ping() {
	if p.closed.Load() {
		return
	}
	p.pings.Add(1)
	if p.send("PING") != nil && !stopping.Load() {
		problem("ping_write")
	}
}

func readLoop(i int) {
	p := &peers[i]
	defer func() { p.closed.Store(true); live.Add(-1) }()
	ids := make(map[string]int)
	for {
		_, raw, err := p.conn.Read(context.Background())
		at := time.Now()
		if err != nil {
			if !stopping.Load() {
				problem("disconnected")
			}
			return
		}
		if bytes.Equal(raw, []byte("PONG")) {
			p.pongs.Add(1)
			continue
		}
		var msg struct {
			ID, Type, MessageID, Body string
			Seq                       int
			Acknowledged              bool
		}
		if json.Unmarshal(raw, &msg) != nil {
			problem("invalid_json")
			continue
		}
		if msg.Type == "ACK_RECEIPT" {
			seq, ok := ids[msg.MessageID]
			if !ok {
				problem("unknown_receipt")
				continue
			}
			r := rounds[seq]
			r.mu.Lock()
			if !msg.Acknowledged {
				r.rejected++
			} else if r.ack[i] > 0 {
				r.extraAck++
			} else {
				r.ack[i] = at.Sub(r.start).Nanoseconds()
				r.receipts.Add(1)
			}
			r.mu.Unlock()
			continue
		}
		if msg.Type != "LOAD" || msg.ID == "" || msg.Body != payload || msg.Seq < 0 || msg.Seq >= len(rounds) {
			problem("unexpected_frame")
			continue
		}
		r := rounds[msg.Seq]
		r.mu.Lock()
		if r.id == "" {
			r.id = msg.ID
		}
		_, seen := ids[msg.ID]
		if r.id != msg.ID || (seen && ids[msg.ID] != msg.Seq) {
			r.mismatch++
			r.mu.Unlock()
			continue
		}
		if r.receive[i] > 0 {
			r.duplicate++
			r.mu.Unlock()
			continue
		}
		ids[msg.ID] = msg.Seq
		r.receive[i] = at.Sub(r.start).Nanoseconds()
		r.arrivals.Add(1)
		r.mu.Unlock()
		if p.send(fmt.Sprintf(`{"type":"ACK","id":%q,"receipt":true}`, msg.ID)) != nil {
			problem("ack_write")
		}
	}
}

func dial(i int, addr string) error {
	token, err := post(addr, "token", fmt.Sprintf(`{"userId":"u%d"}`, i))
	if err != nil {
		return fmt.Errorf("token: %w", err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	conn, _, err := websocket.Dial(ctx, "ws://"+addr+"/ws", &websocket.DialOptions{
		HTTPClient: client, HTTPHeader: http.Header{"Authorization": {"Bearer " + token.Token}},
	})
	if err != nil {
		return fmt.Errorf("upgrade: %w", err)
	}
	err = conn.Write(ctx, websocket.MessageText, []byte("PING"))
	if err == nil {
		var msg []byte
		_, msg, err = conn.Read(ctx)
		if err == nil && string(msg) != "PONG" {
			err = fmt.Errorf("expected PONG")
		}
	}
	if err != nil {
		conn.CloseNow()
		return fmt.Errorf("first ping: %w", err)
	}
	peers[i].conn = conn
	live.Add(1)
	go readLoop(i)
	return nil
}

func parallel(n, limit int, fn func(int)) {
	jobs := make(chan int)
	var wg sync.WaitGroup
	for w := 0; w < limit; w++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := range jobs {
				fn(i)
			}
		}()
	}
	for i := 0; i < n; i++ {
		jobs <- i
	}
	close(jobs)
	wg.Wait()
}

func millis(ns int64) float64 { return math.Round(float64(ns)/1e3) / 1000 }
func quantiles(v []int64) map[string]float64 {
	if len(v) == 0 {
		return nil
	}
	sort.Slice(v, func(i, j int) bool { return v[i] < v[j] })
	out := map[string]float64{}
	for _, p := range []int{50, 95, 99, 100} {
		out[fmt.Sprintf("p%d", p)] = millis(v[(len(v)*p-1)/100])
	}
	return out
}

func report(phase string, nodes int) map[string]any {
	var expected, duplicates, extra, rejected, wrong, requests, failed int
	var rx, ack []int64
	var perNode [2][]int64
	var waves []map[string]any
	for seq, r := range rounds {
		if r.phase != phase {
			continue
		}
		r.mu.Lock()
		requests++
		if !r.accepted {
			failed++
		}
		expected += len(peers)
		duplicates += r.duplicate
		rejected += r.rejected
		extra += r.extraAck
		wrong += r.mismatch
		var samples []int64
		for i, t := range r.receive {
			if t > 0 {
				rx = append(rx, t)
				samples = append(samples, t)
				perNode[i%nodes] = append(perNode[i%nodes], t)
			}
			if r.ack[i] > 0 {
				ack = append(ack, r.ack[i])
			}
		}
		waves = append(waves, map[string]any{"seq": seq, "accepted": r.accepted, "http_ms": r.httpMS, "delivery_ms": quantiles(samples), "received": r.arrivals.Load(), "acks": r.receipts.Load(), "duplicates": r.duplicate})
		r.mu.Unlock()
	}
	return map[string]any{"requests": requests, "http_failures": failed, "expected": expected,
		"received": len(rx), "missing": expected - len(rx), "duplicates": duplicates, "id_mismatch": wrong,
		"confirmed": len(ack), "duplicate_acks": extra, "rejected_acks": rejected,
		"delivery_ms": quantiles(rx), "ack_ms": quantiles(ack), "by_node_ms": []any{quantiles(perNode[0]), quantiles(perNode[1])}, "waves": waves}
}

func publish(seq int, addr string) {
	r := rounds[seq]
	body := fmt.Sprintf(`{"companyId":"load","message":{"type":"LOAD","seq":%d,"requireAck":true,"body":%q}}`, seq, payload)
	r.mu.Lock()
	r.start = time.Now()
	r.mu.Unlock()
	resp, err := post(addr, "send/matched/allow-all", body)
	elapsed := time.Since(r.start)
	r.mu.Lock()
	r.httpMS = millis(elapsed.Nanoseconds())
	r.accepted = err == nil && resp.ID != "" && resp.Recipients == len(peers)
	if r.accepted && r.id == "" {
		r.id = resp.ID
	}
	if r.accepted && r.id != resp.ID {
		r.mismatch++
	}
	if !r.accepted {
		fmt.Fprintf(os.Stderr, "send %d: %v, recipients=%d\n", seq, err, resp.Recipients)
	}
	r.mu.Unlock()
	deadline := r.start.Add(35 * time.Second)
	for r.receipts.Load() < int64(len(peers)) && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	fmt.Fprintf(os.Stderr, "%s %02d: HTTP %.1f ms, received %d, ACK %d, elapsed %v\n", r.phase, seq, r.httpMS, r.arrivals.Load(), r.receipts.Load(), time.Since(r.start).Round(time.Millisecond))
}

func main() {
	n := flag.Int("n", 1000, "unique users")
	waves := flag.Int("rounds", 10, "serial broadcasts after two warmups")
	hold := flag.Duration("hold", 0, "minimum full-load hold before final waves")
	ports := flag.Int("source-start", 0, "optional first loopback source port, ending at 49151")
	flag.Parse()
	if *ports != 0 {
		if *ports < 1024 || *ports >= 49152 {
			panic("invalid source port")
		}
		useLocalPorts(*ports)
	}
	if *n < 1 || *n > 32000 || *waves < 1 || *waves > 40 || flag.NArg() < 1 || flag.NArg() > 2 || admin == "" {
		panic("invalid local parameters")
	}
	var nodes []string
	for _, port := range flag.Args() {
		number, err := strconv.Atoi(port)
		if err != nil || number < 1024 || number > 65535 {
			panic("invalid local port")
		}
		nodes = append(nodes, "127.0.0.1:"+port)
	}
	peers = make([]peer, *n)
	for i := 0; i < *waves+5; i++ {
		phase := "serial"
		if i < 2 {
			phase = "warmup"
		} else if i >= 2+*waves {
			phase = "burst"
		}
		rounds = append(rounds, &round{phase: phase, receive: make([]int64, *n), ack: make([]int64, *n)})
	}
	start := time.Now()
	var failures, opened atomic.Int64
	parallel(*n, 32, func(i int) {
		if failures.Load() >= 40 {
			return
		}
		if err := dial(i, nodes[i%len(nodes)]); err != nil {
			if failures.Add(1) <= 3 {
				fmt.Fprintln(os.Stderr, err)
			}
		} else if total := opened.Add(1); total%1000 == 0 {
			fmt.Fprintf(os.Stderr, "opened %d\n", total)
		}
	})
	ready := time.Now()
	connected := live.Load()
	fmt.Fprintf(os.Stderr, "ready %d/%d in %v\n", connected, *n, ready.Sub(start).Round(time.Millisecond))
	res := map[string]any{"nodes": len(nodes), "target": *n, "ready": connected, "dial_errors": failures.Load(), "ramp_ms": millis(ready.Sub(start).Nanoseconds())}
	if connected == int64(*n) && failures.Load() == 0 {
		stop := make(chan struct{})
		done := make(chan struct{})
		go func() {
			defer close(done)
			tick := time.NewTicker(250 * time.Millisecond)
			defer tick.Stop()
			for batch := 0; ; batch = (batch + 1) % 100 {
				select {
				case <-stop:
					return
				case <-tick.C:
				}
				for j := batch; j < *n; j += 100 {
					peers[j].ping()
				}
			}
		}()
		for i := 0; i < *waves+2; i++ {
			if i == 2+*waves/2 && time.Since(ready) < *hold {
				time.Sleep(*hold - time.Since(ready))
			}
			publish(i, nodes[0])
			time.Sleep(150 * time.Millisecond)
		}
		parallel(3, 3, func(i int) { publish(*waves+2+i, nodes[0]) })
		close(stop)
		<-done
		parallel(*n, 32, func(i int) { peers[i].ping() })
		time.Sleep(3 * time.Second)
		var lostPings int64
		for i := range peers {
			lostPings += peers[i].pings.Load() - peers[i].pongs.Load()
		}
		res["unanswered_pings"] = lostPings
		res["held_ms"] = millis(time.Since(ready).Nanoseconds())
		for _, phase := range []string{"warmup", "serial", "burst"} {
			res[phase] = report(phase, len(nodes))
		}
	}
	res["end_live"] = live.Load()
	stopping.Store(true)
	errorsMu.Lock()
	res["problems"] = problems
	json.NewEncoder(os.Stdout).Encode(res)
	errorsMu.Unlock()
	parallel(*n, 32, func(i int) {
		if c := peers[i].conn; c != nil {
			c.Close(websocket.StatusNormalClosure, "done")
		}
	})
}
