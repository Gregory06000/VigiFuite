//go:build android

package main

import (
	"os"
	"time"
	_ "time/tzdata" // leur emplacement change d'une version d'Android à l'autre
)

// Go ne connaît ni le fuseau horaire du téléphone, que l'application lui transmet, ni
// l'emplacement des certificats depuis Android 14. Ceux que l'utilisateur a ajoutés
// sont ignorés, comme Android le recommande.
func init() {
	if zone, err := time.LoadLocation(os.Getenv("TZ")); err == nil {
		time.Local = zone
	}
	certificates := "/apex/com.android.conscrypt/cacerts"
	if _, err := os.Stat(certificates); err != nil {
		certificates = "/system/etc/security/cacerts"
	}
	_ = os.Setenv("SSL_CERT_DIR", certificates)
}
