//go:build linux && !android

package notify

import (
	"context"
	"os"
	"os/exec"
)

// desktopAvailable indique si une notification peut s'afficher ici. Ce n'est pas
// le cas dans un conteneur ou sur un serveur sans écran.
func desktopAvailable() bool {
	_, err := exec.LookPath("notify-send")
	return err == nil && (os.Getenv("DBUS_SESSION_BUS_ADDRESS") != "" || os.Getenv("DISPLAY") != "" || os.Getenv("WAYLAND_DISPLAY") != "")
}

func desktopCommand(ctx context.Context, title, body, _ string) *exec.Cmd {
	if !desktopAvailable() {
		return nil
	}
	return exec.CommandContext(ctx, "notify-send", "--app-name=VigiFuite", "--urgency=critical", "--", title, body)
}
