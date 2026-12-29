//==============================================================================
//
//  Copyright (c) Qualcomm Technologies, Inc. and/or its subsidiaries.
//  All rights reserved.
//  Confidential and Proprietary - Qualcomm Technologies, Inc.
//
//=============================================================================

/** @file
 *  @brief QNN LPAI Context components
 */

#ifndef QNN_LPAI_CONTEXT_H
#define QNN_LPAI_CONTEXT_H

#ifdef __cplusplus
#include <cstdint>
#else
#include <stdint.h>
#endif

#ifdef __cplusplus
extern "C" {
#endif

#include "QnnLpaiTypes.h"

typedef struct {
  uint32_t option;
  void* config;
} QnnLpaiContext_CustomConfig_t;
// clang-format on

typedef enum {
  // see QnnLpaiMem_MemType_t
  QNN_LPAI_CONTEXT_SET_CFG_MODEL_BUFFER_MEM_TYPE =
      QNN_LPAI_CONTEXT_SET_CFG_MODEL_BUFFER_MEM_TYPE_DEFAULT,
  /** Can be set at context level or per graph
   * 1. Context Level
   *    All graphs in the context will run in island mode
   *    Config value: NULL
   *
   * 2. Graph Level
   *    Only graph names specified in configs will run in island
   *    Each config will contain one graph name as a char*
   *    Config value: char* specifying which graph name is to be run in island
   *
   * Note: Both can not be set simultaneously.
   */
  QNN_LPAI_CONTEXT_SET_CFG_ENABLE_ISLAND = QNN_LPAI_CONTEXT_SET_CFG_ENABLE_ISLAND_DEFAULT,
  QNN_LPAI_CONTEXT_SET_CFG_RPC_QOS       = QNN_LPAI_CONTEXT_SET_CFG_RPC_QOS_DEFAULT,
  // Unused, present to ensure 32 bits.
  QNN_LPAI_CONTEXT_SET_CFG_UNDEFINED = 0x7fffffff
} QnnLpaiContext_SetConfigOption_t;

// clang-format off

// QnnLpaiContext_CustomConfig_t initializer macro
#define QNN_LPAI_CONTEXT_CUSTOM_CONFIG_INIT                        \
  {                                                                \
    QNN_LPAI_CONTEXT_SET_CFG_UNDEFINED,               /*option*/   \
    NULL                                              /*config*/   \
  }

/// QnnLpai_FastRPC_QoS_Config_t initializer macro
#define QNN_LPAI_CONTEXT_CUSTOM_CONFIG_FASTRPC_QOS_INIT            \
  {                                                                \
    QNN_LPAI_DISABLE_QOS,                            /*qosMode*/   \
    0                                                /*latency*/   \
  }

// clang-format on
typedef enum {
  QNN_LPAI_DISABLE_QOS = 0,

  /** Control cpu low power modes based on RPC activity in 100 ms window.
   * Recommended for latency sensitive use cases.
   */
  QNN_LPAI_PM_QOS = 1,

  /** DSP driver predicts completion time of a method and send CPU wake up signal to reduce wake up
   * latency. Recommended for moderate latency sensitive use cases. It is more power efficient
   * compared to pm_qos control.
   */
  QNN_LPAI_ADAPTIVE_QOS = 2,

  /**
   * After sending invocation to DSP, CPU will enter polling mode instead of
   * waiting for a glink response. This will boost fastrpc performance by
   * reducing the CPU wakeup and scheduling times. Enabled only for sync RPC
   * calls. Using this option also enables PM QoS with a latency of 100 us.
   */
  QNN_LPAI_POLL_QOS = 3,
} QnnLpai_QoS_Mode_t;

typedef struct {
  QnnLpai_QoS_Mode_t qosMode;
  /** Latency in microseconds.
   *  When QoS mode is set PM or ADAPTIVE, this number represents the target IPC latency between
   * HLOS and ADSP. If QoS mode is set to POLLING, this is the amount of time the HLOS/CPU polls
   * before going to sleep
   */
  uint32_t latency;

} QnnLpai_FastRPC_QoS_Config_t;

#ifdef __cplusplus
}  // extern "C"
#endif

#endif  // QNN_LPAI_CONTEXT_H
