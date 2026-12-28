# Contributing to Argos RAG (`AS-RAG`, SpectraLLM)

First off, thanks for taking the time to contribute! It's people like you that make **Argos RAG (SpectraLLM)** such a great open-source tool.

The following is a set of guidelines for contributing to Argos RAG.

## Local development

For the full install (models, Docker profiles, GPU), see **[Architecture](docs/ARCHITECTURE.md)** and [`.env.example`](.env.example). To build and test the code the way CI does, you need:

- **JDK 25** (Temurin recommended — build target, CI and Docker images are all on Java 25; `.sdkmanrc` pins `25-tem`, use `sdk env` if you have SDKMAN!)
- **Node.js 22** (frontend)
- **Python 3.11** (docparser / reranker services)

> **Claude Code on the web.** Those remote containers ship a JDK 21, which cannot compile a project targeting 25 — and Adoptium is unreachable from behind their proxy, so `.sdkmanrc` does not help there. `.claude/hooks/session-start.sh` installs the JDK named in `backend/pom.xml` from the Ubuntu archive and points `JAVA_HOME` at it, so a session starts on the same Java version CI uses. It only runs remotely; your local toolchain is left alone.

### Everything at once

```bash
./scripts/verify.sh                  # rejoue les contrôles de la CI
./scripts/verify.sh backend shell    # ou seulement certaines sections
./scripts/verify.sh --list           # sections disponibles
```

A check whose tool is missing locally is reported as **SKIPPED**, never counted as passing — a green obtained by running nothing is worse than no green at all. The per-ecosystem commands below remain available when you want to run just one.

### Backend (Java / Spring Boot)

```bash
mvn -B package -f backend/pom.xml            # compile + run tests
mvn -Pstatic-analysis -DskipTests spotbugs:check -f backend/pom.xml   # SpotBugs + find-sec-bugs
```

### Frontend (React / Vite)

```bash
cd frontend
npm ci
npm run lint            # ESLint
npm run test:coverage   # Vitest
npm run build           # tsc + vite
```

### Python services

```bash
pip install -r services/requirements-test.txt
ruff check services/docparser services/reranker
(cd services/docparser && python -m pytest tests/ -q)
(cd services/reranker && python -m pytest tests/ -q)
```

Please run the relevant checks above before opening a pull request — they mirror what the CI enforces.

## How Can I Contribute?

### Reporting Bugs
Bugs are tracked as GitHub issues. When creating a bug report, please include as many details as possible. Use the [Bug Report template](.github/ISSUE_TEMPLATE/bug_report.md).

### Suggesting Enhancements
Enhancements are also tracked as GitHub issues. Please use the [Feature Request template](.github/ISSUE_TEMPLATE/feature_request.md).

### Pull Requests
- Follow the existing code style.
- Update the documentation for any changes.
- Add tests to cover your changes.
- Ensure all tests pass.
- Use the [Pull Request template](.github/PULL_REQUEST_TEMPLATE.md).

## Styleguides

### Git Commit Messages
- Use the present tense ("Add feature" not "Added feature").
- Use the imperative mood ("Move cursor to..." not "Moves cursor to...").
- Limit the first line to 72 characters or less.
- Reference issues and pull requests liberally after the first line.

### Java Styleguide
- Follow standard Spring Boot coding conventions.
- Use meaningful variable and method names.
- Keep methods short and focused on a single task.

### React Styleguide
- Use functional components and hooks.
- Keep components small and reusable.
- Use Tailwind CSS for styling.

### Documentation
- **Where facts live**: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) is the single technical
  reference, [docs/EVOLUTIONS.md](docs/EVOLUTIONS.md) the plan, `CHANGELOG.md` the history, and
  `.env.example` / `application.yml` the defaults. User guides live in `docs/user/`
  (`some-guide.en.md` / `some-guide.fr.md`). Update the architecture document in the same PR as a
  change that alters it, rather than writing a new technical document.
- **Archives**: `archives/` holds retired documents and tools, unchanged and no longer
  maintained. Don't link to them from current docs.
- **Links**: internal Markdown links are checked by `DocumentationLinksTest` (backend test
  suite, so `mvn test` catches them locally before the push) — renaming or deleting a doc
  requires updating every reference.
- **Changelog**: user-visible changes get an entry in `CHANGELOG.md` (section
  `[Non publié]`) in the same PR. GitHub release notes are derived from the changelog,
  not the other way around.

## Questions?
If you have any questions, please feel free to open an issue or contact the maintainers.
