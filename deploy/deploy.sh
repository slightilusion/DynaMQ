#!/usr/bin/env bash
# DynaMQ Cluster Deployment Script
# Uses the multi-stage deploy/Dockerfile and deploy/Dockerfile.admin-ui (no host Maven build required).

set -euo pipefail

echo "=== DynaMQ Cluster Deployment ==="

# 1. Clone or update repository
if [ -d "DynaMQ" ]; then
    echo "Updating repository..."
    cd DynaMQ
    git pull origin master
elif [ -f "deploy/docker-compose.yml" ]; then
    echo "Using current DynaMQ repository..."
else
    echo "Cloning repository..."
    git clone https://github.com/slightilusion/DynaMQ.git
    cd DynaMQ
fi

cd deploy

# 2. Ensure required secrets are configured
if [ -z "${ADMIN_API_KEY:-}" ] && [ ! -f ".env" ]; then
    echo "ERROR: ADMIN_API_KEY is not set and deploy/.env does not exist." >&2
    echo "Copy deploy/.env.example to deploy/.env and set a strong ADMIN_API_KEY first." >&2
    exit 1
fi

# 3. Build and start containers with Docker Compose v2
echo "Building and starting containers..."
docker compose up -d --build

HOST_IP="$(hostname -I 2>/dev/null | awk '{print $1}' || echo "localhost")"
echo "=== Deployment Complete ==="
echo "Admin UI:   http://${HOST_IP}:3000"
echo "Admin API:  http://${HOST_IP}:8000"
echo "MQTT:       ${HOST_IP}:1880"
