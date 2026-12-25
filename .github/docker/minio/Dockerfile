# MinIO 测试镜像：Docker Hub 上的 minio/minio 已下架（CI 实测 pull access denied），
# 改为在 CI 里用官方发布的 linux-amd64 二进制现场构建同名镜像，测试代码无需改动。
FROM debian:bookworm-slim
COPY minio /usr/local/bin/minio
RUN chmod +x /usr/local/bin/minio
ENTRYPOINT ["minio"]
CMD ["server", "/data"]
