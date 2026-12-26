//go:build !windows && !darwin && (!linux || android)

package notify

import (
	"context"
	"os/exec"
)

// desktopAvailable indique si une notification peut s'afficher ici.
func desktopAvailable() bool { return false }

func desktopCommand(context.Context, string, string, string) *exec.Cmd { return nil }
