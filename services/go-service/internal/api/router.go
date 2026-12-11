package api

import (
	"net/http"

	"github.com/go-chi/chi/v5"
	"github.com/go-chi/chi/v5/middleware"
	"github.com/prometheus/client_golang/prometheus/promhttp"
)

// NewRouter constructs the Chi HTTP router. In consumer mode only /health and /metrics are registered.
func NewRouter(h *Handler, apiEnabled bool) http.Handler {
	r := chi.NewRouter()
	r.Use(middleware.Recoverer)
	r.Use(PrometheusMiddleware)

	r.Get("/health", h.Health)
	r.Handle("/metrics", promhttp.Handler())

	if apiEnabled {
		r.Route("/api/v1", func(r chi.Router) {
			r.Post("/accounts", h.CreateAccount)
			r.Get("/accounts/{id}/statement", h.GetStatement)
			r.Post("/transfers", h.CreateTransfer)
			r.Post("/reconciliation/run", h.RunReconciliation)
		})
	}

	return r
}
