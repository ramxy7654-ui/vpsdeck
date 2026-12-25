module vpsdeck/host-agent

go 1.25.0

require (
	github.com/creack/pty v1.1.24
	github.com/jezek/xgb v1.1.1
	github.com/shirou/gopsutil/v4 v4.25.1
	github.com/skip2/go-qrcode v0.0.0-20200617195104-da1b6568686e
	vpsdeck/shared-proto v0.0.0
)

require (
	github.com/ebitengine/purego v0.11.3 // indirect
	github.com/go-ole/go-ole v1.2.6 // indirect
	github.com/hashicorp/yamux v0.1.2 // indirect
	github.com/lufia/plan9stats v0.0.0-20211012122336-39d0f177ccd0 // indirect
	github.com/power-devops/perfstat v0.0.0-20210106213030-5aafc221ea8c // indirect
	github.com/tklauser/go-sysconf v0.3.12 // indirect
	github.com/tklauser/numcpus v0.6.1 // indirect
	github.com/yusufpapurcu/wmi v1.2.4 // indirect
	golang.org/x/sys v0.28.0 // indirect
)

replace vpsdeck/shared-proto => ../shared-proto
