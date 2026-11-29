#include <stdint.h>

extern int opus_encoder_ctl(void *st, int request, ...);

void ridecom_opus_configure_encoder(void *enc, int32_t bitrate_bps, int32_t music_mode) {
    if (!enc) return;
    if (music_mode) {
        opus_encoder_ctl(enc, 4002 /* OPUS_SET_BITRATE_REQUEST */, (int32_t)44000);
        opus_encoder_ctl(enc, 4010 /* OPUS_SET_COMPLEXITY_REQUEST */, (int32_t)8);
        opus_encoder_ctl(enc, 4024 /* OPUS_SET_SIGNAL_REQUEST */, (int32_t)3002 /* OPUS_SIGNAL_MUSIC */);
        opus_encoder_ctl(enc, 4004 /* OPUS_SET_MAX_BANDWIDTH_REQUEST */, (int32_t)1103 /* OPUS_BANDWIDTH_WIDEBAND */);
        opus_encoder_ctl(enc, 4006 /* OPUS_SET_VBR_REQUEST */, (int32_t)1);
        opus_encoder_ctl(enc, 4012 /* OPUS_SET_INBAND_FEC_REQUEST */, (int32_t)0);
        opus_encoder_ctl(enc, 4014 /* OPUS_SET_PACKET_LOSS_PERC_REQUEST */, (int32_t)0);
    } else {
        opus_encoder_ctl(enc, 4002 /* OPUS_SET_BITRATE_REQUEST */, bitrate_bps);
        opus_encoder_ctl(enc, 4010 /* OPUS_SET_COMPLEXITY_REQUEST */, (int32_t)5);
        opus_encoder_ctl(enc, 4024 /* OPUS_SET_SIGNAL_REQUEST */, (int32_t)3001 /* OPUS_SIGNAL_VOICE */);
        opus_encoder_ctl(enc, 4012 /* OPUS_SET_INBAND_FEC_REQUEST */, (int32_t)1);
        opus_encoder_ctl(enc, 4014 /* OPUS_SET_PACKET_LOSS_PERC_REQUEST */, (int32_t)20);
    }
    opus_encoder_ctl(enc, 4016 /* OPUS_SET_DTX_REQUEST */, (int32_t)0);
}
