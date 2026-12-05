.PHONY: hooks

# Enable the pre-push hook in .githooks/ for this clone.
hooks:
	git config core.hooksPath .githooks
