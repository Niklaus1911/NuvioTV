# Time until the user can do something. Remember Last Profile on, one profile, no PIN.
rep() { local n=$1; shift; for k in $(seq $n); do launch "$@"; done; }
b() { serve backend 8098 $1 $2; sleep 1; }
derive small_valid rv <<< "-e phase remember -e id 1
-e phase locks -e map 1=false"
restore rv; expire; save re
b ok 150; launch warmup rv 30 0
rep 5 valid-healthy rv 30 0; rep 5 expired-healthy re 30 0
b off 0;      rep 2 valid-refused rv 30 0; rep 3 expired-refused re 40 0
b drop 500;   rep 3 expired-dropped re 40 0
b hang 0;     rep 2 valid-silent rv 40 0;  rep 3 expired-silent re 40 0
b err 100;    rep 2 expired-http500 re 40 0; screen expired-http500 end
b revoked 100; rep 2 expired-revoked re 40 0; sleep 3; screen expired-revoked end
b ok 4000;    launch expired-slow4s re 60 0; sleep 3; screen expired-slow4s end
