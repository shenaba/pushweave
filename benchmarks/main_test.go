package main

import (
	"testing"
	"time"
)

func TestQuantilesUseNearestRank(t *testing.T) {
	samples := make([]int64, 100)
	for i := range samples {
		samples[i] = int64(100-i) * int64(time.Millisecond)
	}
	got := quantiles(samples)
	if got["p50"] != 50 || got["p95"] != 95 || got["p99"] != 99 || got["p100"] != 100 {
		t.Fatalf("unexpected percentiles %v", got)
	}
}

func TestDuplicateDoesNotMaskMissingConnection(t *testing.T) {
	t.Cleanup(func() { peers = nil; rounds = nil })
	peers = make([]peer, 2)
	r := &round{phase: "serial", accepted: true, receive: []int64{1000000, 0}, ack: []int64{2000000, 0}, duplicate: 1}
	r.arrivals.Store(1)
	r.receipts.Store(1)
	rounds = []*round{r}
	got := report("serial", 2)
	if got["expected"] != 2 || got["missing"] != 1 || got["duplicates"] != 1 || got["received"] != 1 || got["confirmed"] != 1 {
		t.Fatalf("bad counts %v", got)
	}
}
