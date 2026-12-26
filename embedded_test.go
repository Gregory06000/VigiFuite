package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"vigifuite/internal/config"
)

// phone imite l'application Android, qui lance le moteur et dialogue avec lui.
type phone struct {
	*testing.T
	dir, feed string
	blocked   string // raison pour laquelle le téléphone refuse les notifications

	in      *io.PipeWriter
	ended   chan error
	news    chan map[string]any // messages du moteur, demandes de clé exceptées
	url     string
	session string
}

// open lance le moteur, comme à l'ouverture de l'application.
func (p *phone) open() {
	p.Helper()
	env := map[string]string{"VIGIFUITE_DATA": p.dir, "VIGIFUITE_SOURCE_BONJOURLAFUITE": p.feed}
	for i, id := range []string{"HIBP", "XPOSEDORNOT", "ZATAZ", "BLEEPINGCOMPUTER", "DATABREACHES"} {
		env["VIGIFUITE_SOURCE_"+id] = fmt.Sprintf("http://127.0.0.1:%d/", i+1) // personne n'y répond
	}
	conf, err := config.Load(func(name string) string { return env[name] })
	if err != nil {
		p.Fatal(err)
	}
	inR, inW := io.Pipe()
	outR, outW := io.Pipe()
	p.in, p.ended, p.news = inW, make(chan error, 1), make(chan map[string]any, 20)
	go func() {
		p.ended <- embed(context.Background(), conf, inR, outW)
		_ = outW.Close()
	}()
	go func() {
		defer close(p.news)
		for lines := bufio.NewScanner(outR); lines.Scan(); {
			var m map[string]any
			if json.Unmarshal(lines.Bytes(), &m) != nil {
				p.Errorf("message illisible : %s", lines.Bytes())
				continue
			}
			switch m["do"] {
			case "protect", "unprotect": // un vrai téléphone chiffre ; ici, on renverse
				p.send(map[string]any{"id": m["id"], "data": reverse(m["data"].(string))})
				continue
			case "notify":
				p.send(map[string]any{"id": m["id"], "error": p.blocked})
			}
			p.news <- m
		}
	}()
	ready := p.wait("ready")
	p.url, p.session = ready["url"].(string), ready["session"].(string)
}

// reverse échange les deux moitiés d'un texte en base64 de 32 octets.
func reverse(s string) string { return s[20:40] + s[:20] + s[40:] }

func (p *phone) send(m map[string]any) {
	raw, _ := json.Marshal(m)
	_, _ = p.in.Write(append(raw, '\n'))
}

func (p *phone) wait(do string) map[string]any {
	p.Helper()
	for {
		select {
		case m, ok := <-p.news:
			if !ok {
				p.Fatalf("le moteur s'est arrêté avant d'annoncer %q : %v", do, <-p.ended)
			}
			if m["do"] == do {
				return m
			}
		case <-time.After(20 * time.Second):
			p.Fatalf("le moteur n'a pas annoncé %q", do)
		}
	}
}

func (p *phone) close() {
	p.Helper()
	_ = p.in.Close()
	for range p.news { // vide la file, sinon le moteur pourrait attendre
	}
	select {
	case err := <-p.ended:
		if err != nil {
			p.Fatalf("arrêt : %v", err)
		}
	case <-time.After(20 * time.Second):
		p.Fatal("le moteur ne s'est pas arrêté avec l'application")
	}
}

func (p *phone) call(method, path, body string) (int, string) {
	p.Helper()
	r, _ := http.NewRequest(method, p.url+strings.TrimPrefix(path, "/"), strings.NewReader(body))
	if body != "" {
		r.Header.Set("Content-Type", "application/json")
	}
	if p.session != "" {
		r.AddCookie(&http.Cookie{Name: "vigifuite", Value: p.session})
	}
	res, err := http.DefaultClient.Do(r)
	if err != nil {
		p.Fatal(err)
	}
	defer res.Body.Close()
	raw, _ := io.ReadAll(res.Body)
	return res.StatusCode, string(raw)
}

func TestApplicationAndroid(t *testing.T) {
	var mu sync.Mutex
	articles := ""
	publish := func(title, body string) {
		mu.Lock()
		defer mu.Unlock()
		articles += fmt.Sprintf(`<item><title>%s</title><guid>%s</guid><pubDate>%s</pubDate><description>%s</description></item>`, title, title, time.Now().Format(time.RFC1123Z), body)
	}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/feed" {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		mu.Lock()
		defer mu.Unlock()
		fmt.Fprintf(w, `<rss version="2.0"><channel>%s</channel></rss>`, articles)
	}))
	defer srv.Close()
	publish("Mairie de Lyon", "Noms")
	p := &phone{T: t, dir: t.TempDir(), feed: srv.URL + "/feed"}

	// Première ouverture. L'interface ne répond qu'à l'application.
	p.open()
	if m := p.wait("schedule"); m["minutes"] != 60.0 {
		t.Errorf("fréquence annoncée : %v", m["minutes"])
	}
	session := p.session
	p.session = ""
	if code, _ := p.call("GET", "/api/state", ""); code != http.StatusForbidden {
		t.Errorf("une autre application a obtenu le code %d", code)
	}
	p.session = session
	code, state := p.call("GET", "/api/state", "")
	if code != http.StatusOK || !strings.Contains(state, `"protection":"keystore"`) || strings.Contains(state, `"quit":true`) || strings.Contains(state, `"autostart"`) {
		t.Errorf("état : %d %s", code, state)
	}
	if code, body := p.call("GET", "/", ""); code != http.StatusOK || !strings.Contains(body, "VigiFuite") {
		t.Errorf("interface : %d", code)
	}
	if code, body := p.call("POST", "/api/services", `{"name":"Tartempion","domain":"tartempion.fr","email":"alice@exemple.fr"}`); code != http.StatusCreated {
		t.Fatalf("ajout : %d %s", code, body)
	}
	p.call("PATCH", "/api/settings", `{"welcomed":true}`)
	p.wait("schedule")
	for body, want := range map[string]float64{`{"interval":180}`: 180, `{"paused":true}`: 0} {
		p.call("PATCH", "/api/settings", body)
		if m := p.wait("schedule"); m["minutes"] != want && m["minutes"] != nil {
			t.Errorf("%s : fréquence annoncée %v, attendu %v", body, m["minutes"], want)
		}
	}
	p.call("PATCH", "/api/settings", `{"paused":false,"interval":60}`)
	p.wait("schedule")

	// Un essai de notification échoue si Android les bloque, avec la raison.
	p.blocked = "Android bloque les notifications de VigiFuite"
	if code, body := p.call("POST", "/api/channels/desktop/test", ""); code != http.StatusBadGateway || !strings.Contains(body, p.blocked) {
		t.Errorf("essai refusé : %d %s", code, body)
	}
	p.blocked = ""
	if code, body := p.call("POST", "/api/channels/desktop/test", ""); code != http.StatusNoContent {
		t.Errorf("essai : %d %s", code, body)
	}
	p.close()

	// Rien de lisible sur le téléphone.
	for _, name := range []string{"coffre.json", "coffre.cle", "journal.txt"} {
		raw, err := os.ReadFile(filepath.Join(p.dir, name))
		if err != nil {
			t.Fatal(err)
		}
		if bytes.Contains(raw, []byte("alice")) || bytes.Contains(raw, []byte("artempion")) {
			t.Errorf("%s contient des données lisibles", name)
		}
	}
	if raw, _ := os.ReadFile(filepath.Join(p.dir, "coffre.cle")); !bytes.Contains(raw, []byte(":keystore:")) {
		t.Errorf("clé non protégée par le téléphone : %.40s", raw)
	}

	// Application fermée, une fuite est publiée. Une heure plus tard, Android réveille
	// le moteur : la notification part avant que la vérification soit déclarée finie.
	publish("Tartempion", "Mots de passe, adresses e-mail")
	age(t, filepath.Join(p.dir, "cache", "sources.json"), time.Hour)
	p.open()
	p.send(map[string]any{"do": "check"})
	n := p.wait("notify")
	if n["title"] != "🔴 Fuite de données : Tartempion" || !strings.Contains(n["text"].(string), "mots de passe") || !strings.HasPrefix(n["page"].(string), "#/alertes/") {
		t.Errorf("notification : %v", n)
	}
	p.wait("checked")
	id := strings.TrimPrefix(n["page"].(string), "#/alertes/")
	if _, state := p.call("GET", "/api/state", ""); !strings.Contains(state, `"id":"`+id+`"`) {
		t.Errorf("la notification n'ouvre pas l'alerte : %s", id)
	}
	p.close()
}

// Le moteur suivant attend que le précédent ait libéré le dossier.
func TestMoteurPrecedentEnCoursDArret(t *testing.T) {
	srv := httptest.NewServer(http.NotFoundHandler())
	defer srv.Close()
	dir := t.TempDir()
	first := &phone{T: t, dir: dir, feed: srv.URL}
	first.open()
	time.AfterFunc(500*time.Millisecond, func() { _ = first.in.Close() })
	second := &phone{T: t, dir: dir, feed: srv.URL}
	second.open()
	second.close()
	first.close()
}

func age(t *testing.T, path string, d time.Duration) {
	t.Helper()
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	var snaps map[string]map[string]any
	if err := json.Unmarshal(raw, &snaps); err != nil {
		t.Fatal(err)
	}
	for _, s := range snaps {
		for _, k := range []string{"checkedAt", "triedAt", "retryAt"} {
			if v, ok := s[k].(string); ok {
				at, _ := time.Parse(time.RFC3339Nano, v)
				s[k] = at.Add(-d)
			}
		}
	}
	raw, _ = json.Marshal(snaps)
	if err := os.WriteFile(path, raw, 0o600); err != nil {
		t.Fatal(err)
	}
}
