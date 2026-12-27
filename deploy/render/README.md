# Put the demo online with Render's free plan

This runs the whole demo in one container: the ledger, PostgreSQL, the simulated bank,
and the proxy that breaks the bank connection. The bank and the money are simulated.
Anyone with the link can sign in to the shared demo accounts, so never enter real
personal or payment details.

## Settings

Create a **Web Service** from this GitHub repository, or open the settings of an
existing one, and use these values:

| Setting | Value |
| --- | --- |
| Language | Docker |
| Branch | `main` |
| Dockerfile Path | `./deploy/render/Dockerfile` |
| Docker Build Context Directory | `.` |
| Docker Command | Leave empty |
| Health Check Path | `/` |
| Instance type | Free |

No environment variables are needed. The container creates new secrets at every start.

Do not use the `Dockerfile` in the project root. It is for Docker Compose, and its last
part is the load test. A deploy that uses it builds, then stops with
`Start IdempLedgr with demo mode enabled`.

## What to expect

- Render's free servers sleep after 15 minutes without visitors. The next visit has to
  start everything again, which took about 1 min 45 s in a local test at the same size.
  Open the link five minutes before you show it to anyone.
- All payments disappear whenever the app sleeps, restarts or is deployed again.
- The bank connection returns to **Online** every 15 minutes.
- There is one copy of the ledger and no Redis. Request limits and the cached overview
  use the ledger's own memory. For two copies behind a load balancer, use the
  [EC2 setup](../ec2/README.md).
- The two-bank **Break a payment** demo is a separate program and is not included.

## Try it on your computer

This uses the same memory and processor limits as the free plan:

```sh
docker build -f deploy/render/Dockerfile -t idempledgr-render .
docker run --rm --memory 512m --memory-swap 512m --cpus 0.1 -p 127.0.0.1:10000:10000 idempledgr-render
```

Then open [http://localhost:10000](http://localhost:10000).
