# Security

Use the latest published patch. DevSkipper is intended for trusted, local Compose projects. Live commands can run code, pull images and mount host files. Treat application logs as sensitive.

Doctor reports can include service names and missing variable names. Keep them local. Use a trusted PATH when checking runtimes. Review every line of a proposed .env before confirming creation and keep the file out of Git. The doctor never needs secret values pasted into a prompt.

## Reporting a vulnerability

Use **Security → Report a vulnerability** on the GitHub repository when available. If the private reporting link is unavailable, open a public issue requesting a private contact method without posting vulnerability details.

In a private report include the affected version, operating system, Docker and Compose versions, impact and reproduction steps using synthetic data. Remove credentials, private logs and personal paths. Never attach your .env file.
