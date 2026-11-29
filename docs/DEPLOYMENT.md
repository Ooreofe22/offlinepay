# Deploying the backend: Neon + Railway

The deployed setup is one Spring Boot container on **Railway**, talking to a PostgreSQL database on **Neon**. The admin portal is part of the same container, at `/portal/`.

```
 phones (Owo app) ──HTTPS──┐
                           ├──> Railway: Spring Boot (prod profile) ──TLS──> Neon PostgreSQL
 browser (/portal/) ──HTTPS┘
```

## Why Railway rather than Cloud Run

Both run the same Dockerfile. Railway is the better fit here:

- **The server must stay awake.** The planned jobs (releasing held money after 48 hours, releasing unclaimed payments) are `@Scheduled` tasks inside the app. Cloud Run scales to zero and throttles the CPU between requests, so those jobs would only run reliably with `--min-instances=1 --no-cpu-throttling`, which removes most of the free tier.
- **Less setup.** Railway builds the Dockerfile from GitHub on every push, with no container registry or IAM to configure. `railway.json` in the repo already sets the build and the health check.
- **Cost.** Railway's Hobby plan is $5 a month and includes usage credit that covers a small Spring Boot app. Neon's free plan covers the database.

Cloud Run instructions are at the end if you need Google Cloud for another reason.

## 1. Create the Neon database

1. Sign up at [neon.tech](https://neon.tech) and create a project. Pick the region closest to where Railway will run, for example **AWS Europe (Frankfurt)** with Railway's **EU West** region.
2. On the project dashboard, open **Connect**. Turn **Connection pooling off**, so you get the direct endpoint (the host name must *not* contain `-pooler`). The app already has its own pool (Hikari), and Neon's pooler interferes with JDBC prepared statements.
3. Copy the connection string. It looks like this:

   ```
   postgresql://neondb_owner:AbC123xyz@ep-cool-name-123456.eu-central-1.aws.neon.tech/neondb?sslmode=require
   ```

4. Split it into the three variables the app reads:

   | Variable | Value from the example |
   |---|---|
   | `DATABASE_URL` | `jdbc:postgresql://ep-cool-name-123456.eu-central-1.aws.neon.tech/neondb?sslmode=require` |
   | `DATABASE_USERNAME` | `neondb_owner` |
   | `DATABASE_PASSWORD` | `AbC123xyz` |

   The URL starts with `jdbc:`, has no `user:password@` part, and keeps `?sslmode=require`. If Neon adds `&channel_binding=require`, leave that part out.

The tables are created on first start by Flyway, from `src/main/resources/db/migration`. Each later schema change is a new migration file that Flyway applies on the next deploy. The bank's signing key is also generated on first start and stored in the `bank_keys` table, so it survives redeploys.

## 2. Make the secrets

Run this twice, once for each secret:

```bash
openssl rand -base64 48
```

- `JWT_SECRET`: signs the app's login tokens. It needs at least 32 characters.
- `ADMIN_API_KEY`: unlocks the admin portal. It needs at least 24 characters.

The server refuses to start under the prod profile if either one is missing, too short, or still the default.

## 3. Deploy on Railway

1. Sign up at [railway.com](https://railway.com) with GitHub. Choose **New project → Deploy from GitHub repo** and pick this repository. Railway finds `railway.json` and builds the Dockerfile.
2. In the service's **Variables** tab, add:

   | Variable | Value |
   |---|---|
   | `DATABASE_URL` | from step 1 |
   | `DATABASE_USERNAME` | from step 1 |
   | `DATABASE_PASSWORD` | from step 1 |
   | `JWT_SECRET` | from step 2 |
   | `ADMIN_API_KEY` | from step 2 |
   | `RESEND_API_KEY` | from [resend.com](https://resend.com), for the login code emails |
   | `RESEND_FROM` | for example `Owo <onboarding@resend.dev>` |

   Don't set `PORT` (Railway sets it) or `SPRING_PROFILE` (the Dockerfile already sets `prod`).

   Optional: `OFFLINE_LIMIT_UNVERIFIED`. It defaults to `0`, so a phone that can't prove its key is in secure hardware can only pay online. That includes emulators and, for now, iPhones (App Attest isn't verified yet). For a demo with those, set it to a small amount such as `5000`.
3. In **Settings → Networking**, choose **Generate domain**. You get an address like `https://owo-backend-production.up.railway.app`.
4. Wait for the deploy to turn green. The health check calls `/offline/bank-public-key`.
5. Open `https://<your-domain>/portal/` and sign in with your `ADMIN_API_KEY`.

Each push to the branch Railway watches (normally `main`) redeploys the app.

### About the login emails

The prod profile sends one-time codes through Resend. Without a verified domain, Resend only delivers to the email address you signed up to Resend with. That's enough for a demo where every test account uses your own address with a `+` tag, for example `you+ada@gmail.com`. To email anyone, verify a domain in Resend and use it in `RESEND_FROM`.

## 4. Point the app at it

- The Flutter app's base URL becomes `https://<your-domain>`. That's HTTPS, so no cleartext-traffic exception is needed on Android.
- The app should download the bank's public key once from `https://<your-domain>/offline/bank-public-key` and ship it inside the app. It stays the same across redeploys because it lives in Neon.

## Checking it works

```bash
curl https://<your-domain>/offline/bank-public-key
```

```bash
curl -H "X-Admin-Key: $ADMIN_API_KEY" https://<your-domain>/admin/stats
```

The first should return the bank key without any login. The second returns the dashboard numbers, or `401` if the key is wrong.

## Alternative: Google Cloud Run

Use this only if you need Google Cloud. With the gcloud CLI installed and a project selected:

```bash
gcloud run deploy owo-backend --source . --region europe-west1 --allow-unauthenticated --min-instances 1 --no-cpu-throttling --memory 1Gi --set-env-vars "DATABASE_URL=...,DATABASE_USERNAME=...,JWT_SECRET=..."
```

Put `DATABASE_PASSWORD`, `JWT_SECRET` and `ADMIN_API_KEY` in Secret Manager with `--set-secrets` rather than plain env vars. Without `--min-instances 1 --no-cpu-throttling`, the scheduled jobs won't run and every first request waits for Spring Boot to cold-start; with them, expect a monthly bill.
