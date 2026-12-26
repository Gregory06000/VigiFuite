//go:build !windows

package vault

// Hors Windows, la clé repose par défaut sur les droits du fichier (0600).
var system Protector
