import React from 'react';
import { WifiOff } from 'lucide-react';
import { useOnlineStatus } from '../hooks/useOnlineStatus';

export const OfflineIndicator: React.FC = () => {
  const isOnline = useOnlineStatus();

  if (isOnline) return null;

  return (
    <div
      role="status"
      className="fixed bottom-16 left-4 z-50 flex items-center gap-2 rounded-[18px] border border-[#232938] bg-[#151923] px-4 py-2.5 text-xs font-medium text-[#F5F7FB] shadow-lg md:bottom-4"
    >
      <WifiOff className="h-3.5 w-3.5 shrink-0 text-[#6EA8FF]" aria-hidden="true" />
      <span>Offline mode — local APK vault and inspector remain active.</span>
    </div>
  );
};
