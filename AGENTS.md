# GNotifier — shared agent notes

## Sending a notification from this computer

Use the local wrapper directly:

```powershell
gnotify <message>
```

The wrapper handles authentication and UTF-8 encoding. Do not send notifications with `curl` or embed credentials in agent instructions.
