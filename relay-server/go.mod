module vpsdeck/relay-server

go 1.24

require vpsdeck/shared-proto v0.0.0

require github.com/hashicorp/yamux v0.1.2 // indirect

replace vpsdeck/shared-proto => ../shared-proto
