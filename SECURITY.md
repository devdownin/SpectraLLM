# Security Policy — Argos RAG (`AS-RAG`, SpectraLLM)

## Supported Versions

At this time, we only support the latest version of **Argos RAG (SpectraLLM)**. Please ensure you are running the most recent version of the code.

| Version | Supported          |
| ------- | ------------------ |
| latest  | :white_check_mark: |

## Reporting a Vulnerability

If you find a security vulnerability, please do not disclose it publicly. Instead, please report it via [GitHub Security Advisories](https://github.com/devdownin/SpectraLLM/security/advisories/new). We will acknowledge your report within 48 hours and provide a timeline for addressing the issue.

## Security Best Practices

To ensure the security of your Argos RAG instance, we recommend:
1. **Setting `SPECTRA_API_KEY`**: This enables API key authentication for all requests (mandatory under Spring profile `prod`). The web interface then shows a sign-in screen that exchanges the key for an `HttpOnly`, `SameSite=Strict` session cookie. There is a single key and no user accounts yet: anyone who signs in has full access.
2. **Network Isolation**: Run Argos RAG within a private network (or use `deploy/docker/docker-compose.airgap.yml`) and bind published ports to `127.0.0.1` by default.
3. **SSL/TLS Termination**: Use a reverse proxy (like Nginx or Caddy) with SSL/TLS to encrypt traffic to the frontend, MCP (`/mcp`), and OpenAI gateway (`/v1`).
4. **Regular Updates**: Keep the Docker images and dependencies up to date to protect against known vulnerabilities.

We appreciate your help in keeping Argos RAG secure.
