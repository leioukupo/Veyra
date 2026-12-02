# one image, two roles (like beszel-agent / beszel-hub)
FROM python:3.11-slim
RUN pip install --no-cache-dir "websockets>=10,<11"
WORKDIR /opt/veyra/gateway
COPY hub.py agent.py codex_core.py veyra_net.py fake_codex.py selftest.py hatest.py \
     hub.config agent.config hub-loop.sh agent-loop.sh start.sh stop.sh restart.sh ./
EXPOSE 8765
CMD ["python3", "hub.py", "--config", "hub.config"]
