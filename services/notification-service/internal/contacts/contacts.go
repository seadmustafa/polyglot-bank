// Package contacts asks customer-service how to reach a customer, under the notification
// service's own identity (role customer-contact). Events never carry personal data.
package contacts

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/url"
)

// Contact is how to reach one customer.
type Contact struct {
	DisplayName string `json:"displayName"`
	Email       string `json:"email"`
}

// ErrNotFound means customer-service has no such customer.
var ErrNotFound = errors.New("customer not found")

// Tokens supplies the service's access token.
type Tokens interface {
	Token(ctx context.Context) (string, error)
	Invalidate()
}

// Directory looks contacts up in customer-service.
type Directory struct {
	BaseURL string
	Tokens  Tokens
	HTTP    *http.Client
}

// Lookup returns the contact for customerID.
func (d *Directory) Lookup(ctx context.Context, customerID string) (Contact, error) {
	token, err := d.Tokens.Token(ctx)
	if err != nil {
		return Contact{}, err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet,
		d.BaseURL+"/internal/v1/customers/"+url.PathEscape(customerID)+"/contact", nil)
	if err != nil {
		return Contact{}, err
	}
	req.Header.Set("Authorization", "Bearer "+token)
	req.Header.Set("Accept", "application/json")
	res, err := d.HTTP.Do(req)
	if err != nil {
		return Contact{}, fmt.Errorf("customer-service unavailable: %w", err)
	}
	defer func() { _ = res.Body.Close() }()
	switch {
	case res.StatusCode == http.StatusNotFound:
		return Contact{}, ErrNotFound
	case res.StatusCode == http.StatusUnauthorized:
		d.Tokens.Invalidate()
		return Contact{}, errors.New("customer-service rejected the service token")
	case res.StatusCode != http.StatusOK:
		return Contact{}, fmt.Errorf("customer-service answered %d", res.StatusCode)
	}
	var c Contact
	if err := json.NewDecoder(res.Body).Decode(&c); err != nil {
		return Contact{}, fmt.Errorf("unreadable contact: %w", err)
	}
	return c, nil
}
