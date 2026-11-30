// Copyright (c) 2026. All rights reserved.

import React from 'react';
import { Globe } from 'lucide-react';

export const ProviderStatusBadge: React.FC<{ compact?: boolean }> = ({ compact = false }) => {
  return (
    <span className="inline-flex items-center gap-1.5 rounded-full border border-sky-300 bg-sky-50 px-2.5 py-1 text-xs font-semibold text-sky-900 dark:border-sky-700 dark:bg-sky-950/60 dark:text-sky-200">
      <Globe className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
      <span>{compact ? 'Browser Speech' : 'Browser Speech (Web Speech API)'}</span>
    </span>
  );
};
