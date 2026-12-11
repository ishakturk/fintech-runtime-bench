package api

import (
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strconv"

	"github.com/fintech-runtime-bench/go-service/internal/domain"
	"github.com/fintech-runtime-bench/go-service/internal/sanctions"
	"github.com/fintech-runtime-bench/go-service/internal/service"
	"github.com/go-chi/chi/v5"
)

const (
	defaultStatementLimit = 20
	maxStatementLimit     = 200
	defaultReconEntries   = 200000
	maxReconEntries       = 500000
)

type Handler struct {
	runtimeName string
	watchlist   *sanctions.Watchlist
	accountSvc  *service.AccountService
	transferSvc *service.TransferService
	reconSvc    *service.ReconciliationService
}

func NewHandler(
	runtimeName string,
	watchlist *sanctions.Watchlist,
	accountSvc *service.AccountService,
	transferSvc *service.TransferService,
	reconSvc *service.ReconciliationService,
) *Handler {
	return &Handler{
		runtimeName: runtimeName,
		watchlist:   watchlist,
		accountSvc:  accountSvc,
		transferSvc: transferSvc,
		reconSvc:    reconSvc,
	}
}

func (h *Handler) Health(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, domain.HealthResponse{
		Status:          "UP",
		Runtime:         h.runtimeName,
		SanctionsLoaded: h.watchlist.Count(),
	})
}

func (h *Handler) CreateAccount(w http.ResponseWriter, r *http.Request) {
	var req domain.CreateAccountRequest
	if err := decodeJSON(r.Body, &req); err != nil {
		writeError(w, http.StatusBadRequest, "INVALID_JSON", "malformed JSON request body")
		return
	}

	resp, appErr := h.accountSvc.CreateAccount(r.Context(), req)
	if appErr != nil {
		writeJSON(w, appErr.StatusCode, appErr.ToResponse())
		return
	}
	writeJSON(w, http.StatusCreated, resp)
}

func (h *Handler) CreateTransfer(w http.ResponseWriter, r *http.Request) {
	idemKey := r.Header.Get("Idempotency-Key")
	if idemKey == "" {
		writeError(w, http.StatusBadRequest, "MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header is required")
		return
	}

	var req domain.CreateTransferRequest
	if err := decodeJSON(r.Body, &req); err != nil {
		writeError(w, http.StatusBadRequest, "INVALID_JSON", "malformed JSON request body")
		return
	}

	result, appErr := h.transferSvc.ExecuteTransfer(r.Context(), idemKey, req)
	if appErr != nil {
		writeJSON(w, appErr.StatusCode, appErr.ToResponse())
		return
	}

	if result.Replayed {
		w.Header().Set("X-Idempotency-Replayed", "true")
	} else {
		w.Header().Set("X-Idempotency-Replayed", "false")
	}
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(result.StatusCode)
	_, _ = w.Write(result.Body)
}

func (h *Handler) GetStatement(w http.ResponseWriter, r *http.Request) {
	accountID := chi.URLParam(r, "id")

	limit := defaultStatementLimit
	if rawLimit := r.URL.Query().Get("limit"); rawLimit != "" {
		parsed, err := strconv.Atoi(rawLimit)
		if err != nil || parsed < 1 || parsed > maxStatementLimit {
			writeError(w, http.StatusBadRequest, "INVALID_LIMIT", "limit must be an integer between 1 and 200")
			return
		}
		limit = parsed
	}

	offset := 0
	if rawOffset := r.URL.Query().Get("offset"); rawOffset != "" {
		parsed, err := strconv.Atoi(rawOffset)
		if err != nil || parsed < 0 {
			writeError(w, http.StatusBadRequest, "INVALID_OFFSET", "offset must be a non-negative integer")
			return
		}
		offset = parsed
	}

	resp, appErr := h.accountSvc.GetStatement(r.Context(), accountID, limit, offset)
	if appErr != nil {
		writeJSON(w, appErr.StatusCode, appErr.ToResponse())
		return
	}
	writeJSON(w, http.StatusOK, resp)
}

func (h *Handler) RunReconciliation(w http.ResponseWriter, r *http.Request) {
	maxEntries := defaultReconEntries

	if r.Body != nil {
		var req domain.ReconciliationRequest
		err := decodeJSON(r.Body, &req)
		if err != nil && !errors.Is(err, io.EOF) {
			writeError(w, http.StatusBadRequest, "INVALID_JSON", "malformed JSON request body")
			return
		}
		if req.MaxEntries != nil {
			if *req.MaxEntries < 1 || *req.MaxEntries > maxReconEntries {
				writeError(w, http.StatusBadRequest, "INVALID_MAX_ENTRIES", "max_entries must be between 1 and 500000")
				return
			}
			maxEntries = *req.MaxEntries
		}
	}

	resp, appErr := h.reconSvc.RunReconciliation(r.Context(), maxEntries)
	if appErr != nil {
		writeJSON(w, appErr.StatusCode, appErr.ToResponse())
		return
	}
	writeJSON(w, http.StatusOK, resp)
}

func decodeJSON(r io.Reader, dst any) error {
	dec := json.NewDecoder(io.LimitReader(r, 1<<20))
	if err := dec.Decode(dst); err != nil {
		return err
	}
	return nil
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}

func writeError(w http.ResponseWriter, status int, code, message string) {
	writeJSON(w, status, domain.ErrorResponse{
		Code:    code,
		Message: message,
	})
}
