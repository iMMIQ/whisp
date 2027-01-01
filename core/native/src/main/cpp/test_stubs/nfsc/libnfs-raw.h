// SPDX-License-Identifier: LGPL-3.0-or-later
#pragma once

struct nfs_context;
struct rpc_context;

extern "C" {
rpc_context *nfs_get_rpc_context(nfs_context *nfs);
}
