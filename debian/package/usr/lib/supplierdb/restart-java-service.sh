#!/bin/sh
set -eu

exec systemctl restart supplierdb.service
