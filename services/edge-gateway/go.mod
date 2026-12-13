module github.com/seadmustafa/polyglot-bank/services/edge-gateway

go 1.26.0

require (
	github.com/alicebob/miniredis/v2 v2.41.0
	github.com/go-jose/go-jose/v4 v4.1.9
	github.com/redis/go-redis/v9 v9.24.1
)

require (
	github.com/cespare/xxhash/v2 v2.3.0 // indirect
	github.com/yuin/gopher-lua v1.1.1 // indirect
	go.uber.org/atomic v1.12.0 // indirect
	golang.org/x/sys v0.50.0 // indirect
)

require github.com/seadmustafa/polyglot-bank/libs/go-platform v0.0.0

replace github.com/seadmustafa/polyglot-bank/libs/go-platform => ../../libs/go-platform
