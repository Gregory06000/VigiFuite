// Package shell relie le moteur à l'application Android qui l'a lancé et qui affiche
// son interface. Les deux échangent des messages JSON, un par ligne, sur l'entrée et
// la sortie standard : aucun autre programme du téléphone ne peut les lire.
package shell

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"sync"
	"time"
)

// patience est le temps laissé à l'application pour répondre à une demande.
const patience = 20 * time.Second

var errGone = errors.New("l'application s'est fermée")

// message part du moteur. Do indique ce qui est annoncé ou demandé ; seuls les champs
// utiles à cette action sont remplis.
type message struct {
	Do      string `json:"do"`
	ID      int    `json:"id,omitempty"` // présent quand une réponse est attendue
	URL     string `json:"url,omitempty"`
	Session string `json:"session,omitempty"`
	Minutes int    `json:"minutes,omitempty"`
	Title   string `json:"title,omitempty"`
	Text    string `json:"text,omitempty"`
	Page    string `json:"page,omitempty"`
	Data    []byte `json:"data,omitempty"`
	Error   string `json:"error,omitempty"`
}

// order vient de l'application : une réponse, repérée par son numéro, ou une demande.
type order struct {
	ID    int
	Do    string
	Data  []byte
	Error string
}

// Shell est l'application, vue du moteur.
type Shell struct {
	// Checks reçoit les demandes de vérification.
	Checks chan struct{}

	gone chan struct{} // fermé quand l'application n'écoute plus

	mu      sync.Mutex
	out     io.Writer
	last    int
	waiting map[int]chan order
}

// New prépare le dialogue. out est lu par l'application.
func New(out io.Writer) *Shell {
	return &Shell{Checks: make(chan struct{}, 1), gone: make(chan struct{}), out: out, waiting: map[int]chan order{}}
}

// Listen lit les messages de l'application et rend la main quand elle se ferme.
func (s *Shell) Listen(in io.Reader) {
	defer close(s.gone)
	lines := bufio.NewScanner(in)
	for lines.Scan() {
		var o order
		if err := json.Unmarshal(lines.Bytes(), &o); err != nil {
			slog.Warn("message de l'application illisible", "erreur", err)
			continue
		}
		if o.Do == "check" {
			select {
			case s.Checks <- struct{}{}:
			default: // une vérification est déjà demandée
			}
			continue
		}
		s.mu.Lock()
		answer := s.waiting[o.ID]
		delete(s.waiting, o.ID)
		s.mu.Unlock()
		if answer != nil {
			answer <- o
		}
	}
}

func (s *Shell) tell(m message) error {
	raw, err := json.Marshal(m)
	if err != nil {
		return err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	_, err = s.out.Write(append(raw, '\n'))
	return err
}

// ask envoie une demande et attend la réponse.
func (s *Shell) ask(ctx context.Context, m message) ([]byte, error) {
	ctx, cancel := context.WithTimeout(ctx, patience)
	defer cancel()
	answer := make(chan order, 1)
	s.mu.Lock()
	s.last++
	m.ID = s.last
	s.waiting[m.ID] = answer
	s.mu.Unlock()
	defer func() {
		s.mu.Lock()
		delete(s.waiting, m.ID)
		s.mu.Unlock()
	}()

	if err := s.tell(m); err != nil {
		return nil, err
	}
	select {
	case o := <-answer:
		if o.Error != "" {
			return nil, errors.New(o.Error)
		}
		return o.Data, nil
	case <-s.gone:
		return nil, errGone
	case <-ctx.Done():
		return nil, fmt.Errorf("l'application n'a pas répondu : %w", ctx.Err())
	}
}

// Ready annonce l'adresse de l'interface, et le jeton que le moteur exige pour la
// montrer.
func (s *Shell) Ready(url, session string) error {
	return s.tell(message{Do: "ready", URL: url, Session: session})
}

// Schedule indique tous les combien de minutes réveiller le moteur quand
// l'application est fermée ; 0 pour ne pas le réveiller.
func (s *Shell) Schedule(minutes int) error {
	return s.tell(message{Do: "schedule", Minutes: minutes})
}

// Checked annonce la fin de la vérification demandée.
func (s *Shell) Checked() error { return s.tell(message{Do: "checked"}) }

// Failed transmet l'erreur qui empêche le moteur de fonctionner.
func (s *Shell) Failed(cause error) error {
	return s.tell(message{Do: "failed", Error: cause.Error()})
}

// Notify affiche une notification. page est l'écran ouvert quand on la touche.
func (s *Shell) Notify(ctx context.Context, title, text, page string) error {
	_, err := s.ask(ctx, message{Do: "notify", Title: title, Text: text, Page: page})
	return err
}

// Name désigne la protection de la clé du coffre offerte par Android.
func (s *Shell) Name() string { return "keystore" }

// Protect chiffre la clé du coffre avec un secret que le téléphone ne révèle jamais.
func (s *Shell) Protect(key []byte) ([]byte, error) {
	return s.ask(context.Background(), message{Do: "protect", Data: key})
}

// Unprotect déchiffre la clé du coffre.
func (s *Shell) Unprotect(blob []byte) ([]byte, error) {
	return s.ask(context.Background(), message{Do: "unprotect", Data: blob})
}
