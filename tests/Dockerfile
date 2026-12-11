FROM python:3.12-slim

WORKDIR /tests
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY verify_service.py .

ENTRYPOINT ["pytest", "-v", "--tb=short", "verify_service.py"]
