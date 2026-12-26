package shell

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"io"
	"strings"
	"testing"
	"time"
)

// phone imite l'application : elle lit les messages du moteur et y répond.
type phone struct {
	*testing.T
	in  *io.PipeWriter
	out *bufio.Scanner
}

func connect(t *testing.T) (*Shell, *phone) {
	outR, outW := io.Pipe()
	inR, inW := io.Pipe()
	s := New(outW)
	go s.Listen(inR)
	t.Cleanup(func() { _ = inW.Close(); _ = outR.Close() })
	return s, &phone{t, inW, bufio.NewScanner(outR)}
}

func (p *phone) read() (m message) {
	p.Helper()
	if !p.out.Scan() {
		p.Fatal("aucun message du moteur")
	}
	if err := json.Unmarshal(p.out.Bytes(), &m); err != nil {
		p.Fatal(err)
	}
	return m
}

func (p *phone) write(line string) {
	p.Helper()
	if _, err := io.WriteString(p.in, line+"\n"); err != nil {
		p.Fatal(err)
	}
}

func TestAnnonces(t *testing.T) {
	s, p := connect(t)
	go func() {
		_ = s.Ready("http://127.0.0.1:1234/", "jeton")
		_ = s.Schedule(60)
		_ = s.Schedule(0)
		_ = s.Checked()
		_ = s.Failed(errors.New("disque plein"))
	}()
	if m := p.read(); m.Do != "ready" || m.URL != "http://127.0.0.1:1234/" || m.Session != "jeton" {
		t.Errorf("%+v", m)
	}
	if m := p.read(); m.Do != "schedule" || m.Minutes != 60 {
		t.Errorf("%+v", m)
	}
	if m := p.read(); m.Do != "schedule" || m.Minutes != 0 {
		t.Errorf("%+v", m)
	}
	if m := p.read(); m.Do != "checked" || m.ID != 0 {
		t.Errorf("%+v", m)
	}
	if m := p.read(); m.Do != "failed" || m.Error != "disque plein" {
		t.Errorf("%+v", m)
	}
}

func TestDemandes(t *testing.T) {
	s, p := connect(t)
	type result struct {
		data []byte
		err  error
	}
	key, shown := make(chan result, 1), make(chan error, 1)
	go func() { data, err := s.Protect([]byte("clé")); key <- result{data, err} }()
	first := p.read()
	go func() {
		shown <- s.Notify(context.Background(), "Fuite de données : SFR", "Mots de passe.", "#/alertes/a1")
	}()
	second := p.read()
	if first.Do != "protect" || string(first.Data) != "clé" || first.ID == 0 {
		t.Errorf("%+v", first)
	}
	if second.Do != "notify" || second.Title != "Fuite de données : SFR" || second.Text != "Mots de passe." || second.Page != "#/alertes/a1" || second.ID == first.ID {
		t.Errorf("%+v", second)
	}
	// Les réponses peuvent arriver dans le désordre ; le reste est ignoré.
	p.write("ceci n'est pas du JSON")
	p.write(`{"id":999,"data":"eA=="}`)
	p.write(`{"id":2,"error":"Android bloque les notifications"}`)
	p.write(`{"id":1,"data":"` + "YmxvYw==" + `"}`)
	if err := <-shown; err == nil || err.Error() != "Android bloque les notifications" {
		t.Errorf("refus mal transmis : %v", err)
	}
	if r := <-key; r.err != nil || string(r.data) != "bloc" {
		t.Errorf("clé protégée : %q, %v", r.data, r.err)
	}
}

func TestDemandeDeVerification(t *testing.T) {
	s, p := connect(t)
	for range 3 {
		p.write(`{"do":"check"}`) // jamais bloquant, même si le moteur est occupé
	}
	<-s.Checks
}

// Quand l'application se ferme, le moteur ne doit pas attendre une réponse qui ne
// viendra jamais.
func TestApplicationFermee(t *testing.T) {
	s, p := connect(t)
	failed := make(chan error, 1)
	go func() { _, err := s.Unprotect([]byte("bloc")); failed <- err }()
	p.read()
	_ = p.in.Close()
	select {
	case err := <-failed:
		if !errors.Is(err, errGone) {
			t.Errorf("erreur inattendue : %v", err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("la demande est restée en attente")
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	silent := New(io.Discard)
	if err := silent.Notify(ctx, "t", "x", ""); err == nil || !strings.Contains(err.Error(), "pas répondu") {
		t.Errorf("silence mal signalé : %v", err)
	}
}
