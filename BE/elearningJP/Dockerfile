# Stage 1: Build Stage (dùng image có sẵn Maven để không phụ thuộc .mvn/wrapper bị gitignore)
FROM maven:3.9-eclipse-temurin-21-alpine AS builder

WORKDIR /app

# Pre-fetch dependencies for layer caching
COPY pom.xml ./
RUN mvn -B dependency:go-offline

# Copy application source code and build
COPY src ./src
RUN mvn -B clean package -DskipTests

# Stage 2: Production Runtime Stage
FROM eclipse-temurin:21-jdk-alpine AS runner

WORKDIR /app

# Create non-root system user for security
RUN addgroup -S appgroup && adduser -S appuser -G appgroup

# Copy compiled JAR from builder stage
COPY --from=builder /app/target/*.jar app.jar

# Set ownership to non-root user
RUN chown -R appuser:appgroup /app
USER appuser

EXPOSE 8080

ENV SPRING_PROFILES_ACTIVE=dev \
    JAVA_OPTS="-Xms256m -Xmx512m -XX:+UseG1GC"

# Healthcheck (dùng Actuator /actuator/health để hoạt động ngay cả khi tắt Swagger ở production)
HEALTHCHECK --interval=30s --timeout=5s --start-period=45s --retries=3 \
  CMD wget --no-verbose --tries=1 --spider "http://localhost:${PORT:-8080}/actuator/health" || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
