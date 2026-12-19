SHELL := /bin/sh
MVN ?= mvn
COMPOSE ?= docker compose

.PHONY: help db-up db-down run build test package loadtest up down logs clean

help:
	@echo "weft — durable execution for AI agents"
	@echo ""
	@echo "  make db-up      Start PostgreSQL 16 on localhost:5433 (Docker)"
	@echo "  make run        Run the app on http://localhost:8088 (needs db-up)"
	@echo "  make test       Unit + Testcontainers integration tests"
	@echo "  make package    Build the executable jar"
	@echo "  make loadtest   Run the Node load generator against a running app"
	@echo "  make up         Build and start the full stack (app, Prometheus :9090, Grafana :3001)"
	@echo "  make down       Stop the full stack"
	@echo "  make logs       Tail app logs from the full stack"
	@echo "  make clean      Remove build output"

db-up:
	$(COMPOSE) up -d postgres

db-down:
	$(COMPOSE) down

run:
	$(MVN) -q spring-boot:run

build:
	$(MVN) -q -DskipTests compile

test:
	$(MVN) test

package:
	$(MVN) -q -DskipTests package

loadtest:
	node loadtest/loadtest.mjs

up:
	$(COMPOSE) --profile full up -d --build

down:
	$(COMPOSE) --profile full down

logs:
	$(COMPOSE) --profile full logs -f app

clean:
	$(MVN) -q clean
