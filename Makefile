SHELL := /bin/sh
MVN ?= mvn
COMPOSE ?= docker compose

.PHONY: help db-up db-down run build test package install loadtest up down logs clean

help:
	@echo "weft — durable execution framework for AI agents (Java 21 + Spring Boot)"
	@echo ""
	@echo "  make db-up      Start PostgreSQL 16 on localhost:5433 (Docker)"
	@echo "  make run        Install modules and run weft-demo on http://localhost:8088 (needs db-up)"
	@echo "  make test       All unit, auto-configuration and Testcontainers integration tests"
	@echo "  make package    Build all module jars (demo jar is executable)"
	@echo "  make install    Install weft-core and weft-spring-boot-starter into the local Maven repo"
	@echo "  make loadtest   Run the Node load generator against a running demo"
	@echo "  make up         Build and start the full stack (demo app, Prometheus :9090, Grafana :3001)"
	@echo "  make down       Stop the full stack"
	@echo "  make logs       Tail app logs from the full stack"
	@echo "  make clean      Remove build output from all modules"

db-up:
	$(COMPOSE) up -d postgres

db-down:
	$(COMPOSE) down

run:
	$(MVN) -q -DskipTests -pl weft-demo -am install
	$(MVN) -q -pl weft-demo spring-boot:run

build:
	$(MVN) -q -DskipTests compile

test:
	$(MVN) test

package:
	$(MVN) -q -DskipTests package

install:
	$(MVN) -q -DskipTests install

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
