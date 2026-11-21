#!/system/bin/sh
# 首次启动：解压 Layer1（ubuntu rootfs）到 %R%
# 解压成功后由 Java 侧删除临时 tar，避免长期占用 120MB
mkdir -p %R% && tar -xzf %F%/layer1.tar.gz -C %R% && echo EXTRACT1_OK
