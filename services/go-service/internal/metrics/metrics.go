package metrics

import (
	"github.com/prometheus/client_golang/prometheus"
)

var (
	HTTPRequestsTotal = prometheus.NewCounterVec(
		prometheus.CounterOpts{
			Name: "http_requests_total",
			Help: "Total number of HTTP requests processed.",
		},
		[]string{"method", "path", "status"},
	)

	HTTPRequestDurationSeconds = prometheus.NewHistogramVec(
		prometheus.HistogramOpts{
			Name:    "http_request_duration_seconds",
			Help:    "HTTP request latency distribution in seconds.",
			Buckets: []float64{0.001, 0.0025, 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0},
		},
		[]string{"method", "path", "status"},
	)

	ClearingMessagesProcessedTotal = prometheus.NewCounter(
		prometheus.CounterOpts{
			Name: "clearing_messages_processed_total",
			Help: "Total number of async clearing messages processed from Redpanda.",
		},
	)
)

// Register registers all custom service metrics with the default Prometheus registry
// (which already exposes Go runtime and OS process collectors).
func Register() {
	prometheus.MustRegister(
		HTTPRequestsTotal,
		HTTPRequestDurationSeconds,
		ClearingMessagesProcessedTotal,
	)
}
