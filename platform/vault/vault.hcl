# Local Vault for Docker Compose: file storage on a volume, so the PII key (and with it every
# encrypted customer) survives a restart. Not a production setup: see platform/vault/server.sh.
storage "file" {
  path = "/vault/file"
}

listener "tcp" {
  address     = "0.0.0.0:8200"
  tls_disable = true
}

api_addr      = "http://vault:8200"
disable_mlock = true
ui            = false
