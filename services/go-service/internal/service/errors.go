package service

import "github.com/fintech-runtime-bench/go-service/internal/domain"

// AppError represents a structured HTTP error returned by service methods.
type AppError struct {
	StatusCode int
	Code       string
	Message    string
}

func (e *AppError) Error() string {
	return e.Code + ": " + e.Message
}

func (e *AppError) ToResponse() domain.ErrorResponse {
	return domain.ErrorResponse{
		Code:    e.Code,
		Message: e.Message,
	}
}

func newAppError(status int, code, msg string) *AppError {
	return &AppError{
		StatusCode: status,
		Code:       code,
		Message:    msg,
	}
}
