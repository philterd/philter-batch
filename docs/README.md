# Philter Batch Documentation

The documentation files here are markdown files used by MkDocs.

To build the documentation website, first install MkDocs:

```
python3 -m venv venv
source ./venv/bin/activate
python3 -m pip install -r requirements.txt
```

Next, build the site:

```
mkdocs build
```

The build is strict: a broken link or anchor fails it, as it does in the pull request build.

To serve the documentation website while editing:

```
mkdocs serve --no-strict
```

Indent code blocks and lists inside a list item by four spaces. GitHub accepts fewer, but MkDocs does not.

## Publishing

`.github/workflows/docs.yml` publishes the site to <https://philterd.github.io/philter-batch/>:

- A push to `main` that changes `docs/` publishes it as `dev`. Readers land on `dev` until the first release.
- A version tag, such as `0.1.0`, publishes it under that version and as `latest`, where readers then land.

Run the workflow by hand to publish the docs under another name.
