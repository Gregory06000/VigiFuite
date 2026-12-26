package notify

import (
	"context"
	"errors"
	"strings"

	"vigifuite/internal/model"
	"vigifuite/internal/text"
)

// DesktopAvailable indique si une notification du système peut s'afficher ici.
func (s *Sender) DesktopAvailable() bool { return s.System != nil || desktopAvailable() }

// sendDesktop affiche une notification du système. Les textes sont transmis
// comme arguments ou variables d'environnement, jamais insérés dans une ligne de
// commande : un nom de service piégé ne peut rien exécuter.
func (s *Sender) sendDesktop(ctx context.Context, m model.Message) error {
	title := badge(m.Level) + " " + m.Title
	if s.System != nil {
		return s.System(ctx, title, desktopBody(m), m.Page)
	}
	cmd := desktopCommand(ctx, title, desktopBody(m), s.AppURL+m.Page)
	if cmd == nil {
		return errors.New("les notifications du système ne sont pas disponibles sur cet appareil")
	}
	if err := cmd.Run(); err != nil {
		return errors.New("le système a refusé d'afficher la notification")
	}
	return nil
}

// desktopBody résume un message en quelques mots.
func desktopBody(m model.Message) string {
	switch len(m.Items) {
	case 0:
		return m.Text
	case 1:
		return text.Truncate(m.Items[0].Lines[0], 180)
	}
	var names []string
	for _, it := range m.Items {
		names = append(names, it.Name)
	}
	return text.Truncate(strings.Join(names, ", "), 180)
}
