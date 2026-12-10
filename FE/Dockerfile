# Stage 1: Build React + Vite SPA
FROM node:22-alpine AS builder

WORKDIR /app

# Copy package files first for Docker layer caching
COPY package.json package-lock.json ./
RUN npm ci

# Copy source code
COPY . .

# Vite nhúng các biến VITE_* vào bundle tại thời điểm build
ARG VITE_API_BASE_URL=/api/v1
ARG VITE_AI_API_URL=/ai
ARG VITE_GOOGLE_CLIENT_ID=
ARG VITE_VAPID_PUBLIC_KEY=
ARG VITE_WS_URL=

ENV VITE_API_BASE_URL=$VITE_API_BASE_URL \
    VITE_AI_API_URL=$VITE_AI_API_URL \
    VITE_GOOGLE_CLIENT_ID=$VITE_GOOGLE_CLIENT_ID \
    VITE_VAPID_PUBLIC_KEY=$VITE_VAPID_PUBLIC_KEY \
    VITE_WS_URL=$VITE_WS_URL

RUN npm run build

# Stage 2: Serve static files via Nginx
FROM nginx:1.27-alpine AS runner

COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=builder /app/dist /usr/share/nginx/html

EXPOSE 80

HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
    CMD wget --no-verbose --tries=1 --spider http://127.0.0.1:80/ || exit 1

CMD ["nginx", "-g", "daemon off;"]
