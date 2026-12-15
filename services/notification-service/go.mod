module github.com/seadmustafa/polyglot-bank/services/notification-service

go 1.26.0

require (
	github.com/lib/pq v1.12.3
	github.com/seadmustafa/polyglot-bank/libs/go-platform v0.0.0
	github.com/twmb/franz-go v1.22.4
	github.com/twmb/franz-go/pkg/kfake v0.0.0-20261214214344-4ca0d4d8ff4a
)

require (
	github.com/klauspost/compress v1.20.5 // indirect
	github.com/pierrec/lz4/v4 v4.1.34 // indirect
	github.com/twmb/franz-go/pkg/kmsg v1.15.2 // indirect
)

replace github.com/seadmustafa/polyglot-bank/libs/go-platform => ../../libs/go-platform
