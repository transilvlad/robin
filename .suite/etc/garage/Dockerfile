# Garage, a self-hosted S3 compatible object store, for docker-compose.s3.yaml.
# Garage's own image holds only its binary; a shell around it lets start.sh
# write the configuration from the suite's secrets and create the bucket and
# Robin's key on the first start.
ARG GARAGE_IMAGE=dxflrs/garage:v2.6.0
FROM ${GARAGE_IMAGE} AS garage

FROM alpine:3.23
COPY --from=garage /garage /usr/local/bin/garage
COPY start.sh /usr/local/bin/suite-garage-start
RUN chmod 755 /usr/local/bin/suite-garage-start
ENV GARAGE_CONFIG_FILE=/run/garage/garage.toml
ENTRYPOINT ["/usr/local/bin/suite-garage-start"]
