MVN ?= mvn
.PHONY: build verify dev

build:
	npm --prefix web ci --no-audit --no-fund
	npm --prefix web run build
	$(MVN) -B -ntp -f backend/pom.xml clean package

verify: build
	python3 scripts/check_golden_ledger.py
	python3 scripts/dev.py --verify

dev: build
	python3 scripts/dev.py --port 8080
