# Put the demo online with Amazon EC2

This runs the IdempLedgr demo on one small server with HTTPS. The bank and the
money are simulated. Anyone with the link can sign in to the shared demo accounts,
so never enter real personal or payment details.

## 1. Create the server

In the AWS console, open **EC2**, then **Launch instance**.

| Setting | Choose |
| --- | --- |
| Image | Ubuntu Server 24.04 LTS, 64-bit Arm |
| Instance type | `t4g.small` (2 GB). Check that your account shows it as free tier eligible |
| Key pair | Create one and keep the downloaded file private |
| Storage | 20 GB, gp3 |
| Inbound rules | SSH (22) from **My IP**, HTTP (80) and HTTPS (443) from anywhere |

For an Intel or AMD server, choose the 64-bit x86 image and `t3.small` instead.

Then open **Elastic IPs**, allocate one, and associate it with the server so its
address stays the same. In **Billing**, create a budget alert. AWS charges for the
server, storage and public IP address, and takes the cost from your credits first.

## 2. Get a free web address

HTTPS needs a name, not only an IP address. Create a name at
[DuckDNS](https://www.duckdns.org) and set it to the Elastic IP. If you own a domain,
add an `A` record instead.

## 3. Install

On your computer, connect to the server:

```sh
ssh -i your-key.pem ubuntu@YOUR_ELASTIC_IP
```

On the server, run these commands with your own name in the last one:

```sh
git clone https://github.com/aniket889999/IdempLedgr.git
cd IdempLedgr
sudo ./deploy/ec2/setup.sh your-name.duckdns.org
```

The script installs Docker, adds swap space, creates new secrets, builds the app and
starts it. When it prints `Done`, open the address it shows. The first HTTPS
certificate can take a minute.

## What the public setup changes

- Only the web server is open to the internet. The database, Redis, bank, and bank proxy are not.
- Two copies of the ledger run behind the web server. If one stops, the other takes over.
  Both are on one server, so this does not protect against the server itself stopping.
- Each visitor address has a limit on logins, changes and reads per minute.
- The database password, API tokens, and bank signing key are new and random. They are
  in `deploy/ec2/.env`, which Git ignores. Do not share that file.
- The demo operator cannot issue or revoke client tokens, and metrics are not public.
- The bank connection returns to **Online** every 15 minutes.
- All demo payments are deleted every night at 03:30 India time.
- Prometheus and Grafana are left out to save memory.

The demo passwords are still public, because visitors need them. Visitors share the same
balance and bank switch, and people on the same network share one request limit. Before a live presentation, run the reset command below.

The two-bank **Break a payment** demo is a separate program and is not included.

## Everyday commands

Run these on the server, inside the `IdempLedgr` folder.

| Task | Command |
| --- | --- |
| See if everything is healthy | `sudo ./deploy/ec2/dc.sh ps` |
| Read the ledger's log | `sudo ./deploy/ec2/dc.sh logs --tail 50 ledger` |
| Start again with clean data | `sudo ./deploy/ec2/reset-demo.sh` |
| Set the bank to Online | `sudo ./deploy/ec2/bank-online.sh` |
| Install an update | `git pull && sudo ./deploy/ec2/setup.sh your-name.duckdns.org` |
| Stop the site | `sudo ./deploy/ec2/dc.sh down` |

`setup.sh` keeps an existing `.env`. To change the web address later, edit
`SITE_ADDRESS` in that file and run `setup.sh` again.

To stop all charges, terminate the instance and release the Elastic IP in the AWS console.
